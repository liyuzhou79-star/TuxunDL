package config

import (
	"encoding/json"
	"os"
	"path/filepath"
	"sync"

	"github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
)

type OverrideSlot int

const (
	OverrideSlotPersist OverrideSlot = iota
	OverrideSlotSession
)

const defaultPersistOverride = `{}`
const defaultSessionOverride = `{}`

// overrideMu serializes every override read/write/clear (#22):
// sessionOverride was a bare global raced by concurrent JNI calls,
// and the persist file could be read mid-write by the config
// pipeline while another call was replacing it.
var overrideMu sync.Mutex

var sessionOverride = defaultSessionOverride

func overridePersistPath() string {
	return constant.Path.Resolve("override.json")
}

// Keys the Kotlin ConfigurationOverride model knows about. Anything
// else in override.json (e.g. dns.direct-nameserver,
// dns.fake-ip-range, hand-added mihomo keys) is unknown to the model
// and used to be silently dropped on every read-modify-write round
// trip (#22); WriteOverride now carries unknown keys over from the
// previous content. Deleting an unknown key therefore takes
// ClearOverride (reset), which is the only UI that promises a full
// reset anyway.
var knownOverrideKeys = map[string]bool{
	"port": true, "socks-port": true, "redir-port": true,
	"tproxy-port": true, "mixed-port": true, "authentication": true,
	"allow-lan": true, "bind-address": true, "mode": true,
	"tuxundl-tor": true, "log-level": true, "ipv6": true,
	"external-controller": true, "external-controller-tls": true,
	"external-controller-cors": true, "secret": true, "hosts": true,
	"unified-delay": true, "geodata-mode": true,
	"tcp-concurrent": true, "find-process-mode": true, "dns": true,
	"clash-for-android": true, "sniffer": true, "geox-url": true,
}

var knownOverrideDnsKeys = map[string]bool{
	"enable": true, "prefer-h3": true, "listen": true, "ipv6": true,
	"use-hosts": true, "enhanced-mode": true, "nameserver": true,
	"fallback": true, "default-nameserver": true,
	"fake-ip-filter": true, "fake-ip-filter-mode": true,
	"fallback-filter": true, "nameserver-policy": true,
	"respect-rules": true, "proxy-server-nameserver": true,
}

func ReadOverride(slot OverrideSlot) string {
	overrideMu.Lock()
	defer overrideMu.Unlock()

	switch slot {
	case OverrideSlotPersist:
		// os.ReadFile opens and closes the file; the old code
		// never closed it and leaked one fd per read (#22).
		buf, err := os.ReadFile(overridePersistPath())
		if err != nil {
			return defaultPersistOverride
		}

		return string(buf)
	case OverrideSlotSession:
		return sessionOverride
	}

	return ""
}

// mergeUnknownOverrideKeys returns content with the unknown keys of
// previous carried over (top level and inside "dns"). It reports
// false when either side is not a JSON object: a previous content
// that no longer parses must never be silently overwritten by the
// empty object the Kotlin side falls back to (#22) — the caller
// refuses the write and the reset path (ClearOverride) is the way
// back.
func mergeUnknownOverrideKeys(previous, content string) (string, bool) {
	// An empty previous file holds nothing to preserve (an old
	// truncated write could leave one); only a non-empty file
	// that no longer parses is refused below.
	if len(previous) == 0 {
		previous = defaultPersistOverride
	}

	var prev map[string]json.RawMessage
	if err := json.Unmarshal([]byte(previous), &prev); err != nil {
		return "", false
	}

	var next map[string]json.RawMessage
	if err := json.Unmarshal([]byte(content), &next); err != nil {
		return "", false
	}
	if next == nil {
		next = map[string]json.RawMessage{}
	}

	for key, value := range prev {
		if !knownOverrideKeys[key] {
			if _, present := next[key]; !present {
				next[key] = value
			}
		}
	}

	if rawPrevDns, ok := prev["dns"]; ok {
		var prevDns map[string]json.RawMessage
		if err := json.Unmarshal(rawPrevDns, &prevDns); err == nil {
			var nextDns map[string]json.RawMessage
			if rawNextDns, ok := next["dns"]; ok {
				_ = json.Unmarshal(rawNextDns, &nextDns)
			}
			if nextDns == nil {
				nextDns = map[string]json.RawMessage{}
			}

			changed := false
			for key, value := range prevDns {
				if !knownOverrideDnsKeys[key] {
					if _, present := nextDns[key]; !present {
						nextDns[key] = value
						changed = true
					}
				}
			}

			if changed {
				if merged, err := json.Marshal(nextDns); err == nil {
					next["dns"] = merged
				}
			}
		}
	}

	merged, err := json.Marshal(next)
	if err != nil {
		return "", false
	}

	return string(merged), true
}

func WriteOverride(slot OverrideSlot, content string) {
	overrideMu.Lock()
	defer overrideMu.Unlock()

	switch slot {
	case OverrideSlotPersist:
		path := overridePersistPath()

		previous := defaultPersistOverride
		if buf, err := os.ReadFile(path); err == nil {
			previous = string(buf)
		}

		merged, ok := mergeUnknownOverrideKeys(previous, content)
		if !ok {
			// Existing override.json is damaged (or the new
			// content is not a JSON object): refuse to
			// overwrite instead of wiping every override
			// setting (#22).
			log.Warnln("WriteOverride refused: existing override.json is not valid JSON; reset the override to recover")
			return
		}

		// Atomic replace (#20/#22): write a temp file in the
		// same directory, fsync, then rename over the target,
		// so a crash mid-write can never leave a truncated
		// override.json behind.
		tmp := path + ".tmp"
		file, err := os.OpenFile(tmp, os.O_WRONLY|os.O_TRUNC|os.O_CREATE, 0600)
		if err != nil {
			log.Warnln("WriteOverride: %s", err.Error())
			return
		}

		if _, err := file.WriteString(merged); err != nil {
			_ = file.Close()
			_ = os.Remove(tmp)
			log.Warnln("WriteOverride: %s", err.Error())
			return
		}
		if err := file.Sync(); err != nil {
			_ = file.Close()
			_ = os.Remove(tmp)
			log.Warnln("WriteOverride: %s", err.Error())
			return
		}
		if err := file.Close(); err != nil {
			_ = os.Remove(tmp)
			log.Warnln("WriteOverride: %s", err.Error())
			return
		}
		if err := os.Rename(tmp, path); err != nil {
			_ = os.Remove(tmp)
			log.Warnln("WriteOverride: %s", err.Error())
			return
		}

		// Best-effort directory fsync so the rename itself
		// survives a power loss.
		if dir, err := os.Open(filepath.Dir(path)); err == nil {
			_ = dir.Sync()
			_ = dir.Close()
		}
	case OverrideSlotSession:
		merged, ok := mergeUnknownOverrideKeys(sessionOverride, content)
		if !ok {
			log.Warnln("WriteOverride refused: session override is not valid JSON")
			return
		}

		sessionOverride = merged
	}
}

func ClearOverride(slot OverrideSlot) {
	overrideMu.Lock()
	defer overrideMu.Unlock()

	switch slot {
	case OverrideSlotPersist:
		_ = os.Remove(overridePersistPath())
		_ = os.Remove(overridePersistPath() + ".tmp")
	case OverrideSlotSession:
		sessionOverride = defaultSessionOverride
	}
}

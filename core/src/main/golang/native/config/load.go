package config

import (
	"errors"
	"fmt"
	"os"
	P "path"
	"runtime"
	"sync"
	"sync/atomic"

	"cfa/native/app"
	"cfa/native/common"

	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/hub"
	"github.com/metacubex/mihomo/log"
)

// logDns logs a one-line summary of the effective DNS settings.
// The full dns: section must never reach the log: it carries custom
// nameserver addresses and DoH URLs with tokens (#25). Counts and
// switches are enough to tell which shape a profile loaded with.
func logDns(cfg *config.RawConfig) {
	dns := &cfg.DNS

	policy, proxyPolicy := 0, 0
	if dns.NameServerPolicy != nil {
		policy = dns.NameServerPolicy.Len()
	}
	if dns.ProxyServerNameserverPolicy != nil {
		proxyPolicy = dns.ProxyServerNameserverPolicy.Len()
	}

	log.Infoln("dns: enable=%v enhanced-mode=%s ipv6=%v respect-rules=%v nameserver=%d fallback=%d default-nameserver=%d proxy-server-nameserver=%d direct-nameserver=%d nameserver-policy=%d proxy-server-nameserver-policy=%d fake-ip-filter=%d",
		dns.Enable, dns.EnhancedMode.String(), dns.IPv6, dns.RespectRules,
		len(dns.NameServer), len(dns.Fallback), len(dns.DefaultNameserver),
		len(dns.ProxyServerNameserver), len(dns.DirectNameServer),
		policy, proxyPolicy, len(dns.FakeIPFilter))
}

// maxConfigBytes caps config.yaml both at fetch time (fetch.go)
// and here, so a huge local file cannot be read whole into memory
// and parsed (#7).
const maxConfigBytes = 32 << 20

func UnmarshalAndPatch(profilePath string) (*config.RawConfig, error) {
	configPath := P.Join(profilePath, "config.yaml")

	if info, err := os.Stat(configPath); err == nil && info.Size() > maxConfigBytes {
		return nil, fmt.Errorf("配置文件过大，超过 %d MB 上限，已取消加载", maxConfigBytes>>20)
	}

	configData, err := os.ReadFile(configPath)
	if err != nil {
		return nil, fmt.Errorf("读取配置文件失败：%s", common.ScrubURLs(err.Error()))
	}

	rawConfig, err := config.UnmarshalRawConfig(configData)
	if err != nil {
		return nil, humanizeConfigError(err)
	}

	if err := process(rawConfig, profilePath); err != nil {
		return nil, humanizeConfigError(err)
	}

	return rawConfig, nil
}

func Parse(rawConfig *config.RawConfig) (*config.Config, error) {
	cfg, err := config.ParseRawConfig(rawConfig)
	if err != nil {
		return nil, humanizeConfigError(err)
	}

	return cfg, nil
}

// Load generation (#3). Every Load takes the next generation;
// InvalidateLoad (Kotlin load timeout, blackhole entry) and
// LoadDefault (core reset) bump it without applying anything, and
// a newer Load supersedes an older one still parsing. ApplyConfig
// only runs when the generation is still current, checked under
// applyMu so the check and the apply are atomic against reset and
// against another load's apply: a load that finishes late — after
// the 30s Kotlin timeout, after the service stopped and reset, or
// after a newer config already applied — is discarded instead of
// resurrecting listeners and overwriting the current config.
var loadGeneration atomic.Uint64
var applyMu sync.Mutex

var errLoadSuperseded = errors.New("profile load superseded by a newer load or reset")

// InvalidateLoad makes any in-flight Load discard its result
// instead of applying it. It does not touch the running config,
// so a reload timeout keeps the previous config running.
func InvalidateLoad() {
	loadGeneration.Add(1)
}

func Load(path string) error {
	generation := loadGeneration.Add(1)

	rawCfg, err := UnmarshalAndPatch(path)
	if err != nil {
		log.Errorln("Load %s: %s", path, common.ScrubURLs(err.Error()))

		return err
	}

	logDns(rawCfg)

	cfg, err := Parse(rawCfg)
	if err != nil {
		log.Errorln("Load %s: %s", path, common.ScrubURLs(err.Error()))

		return err
	}

	applyMu.Lock()
	if loadGeneration.Load() != generation {
		applyMu.Unlock()
		log.Warnln("Load %s: discarded, superseded before apply", path)

		return errLoadSuperseded
	}

	// like hub.Parse()
	hub.ApplyConfig(cfg)

	app.ApplySubtitlePattern(rawCfg.ClashForAndroid.UiSubtitlePattern)
	applyMu.Unlock()

	runtime.GC()

	return nil
}

func LoadDefault() {
	// Reset invalidates any in-flight load first (#3), then applies
	// the default config under the same mutex a load applies under,
	// so the two can never interleave into the stale config winning.
	loadGeneration.Add(1)

	cfg, err := config.Parse([]byte{})
	if err != nil {
		panic(err.Error())
	}

	applyMu.Lock()
	hub.ApplyConfig(cfg)
	applyMu.Unlock()
}

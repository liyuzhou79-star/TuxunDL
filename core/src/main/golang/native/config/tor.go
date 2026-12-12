package config

import (
	"encoding/json"
	"strings"

	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
	T "github.com/metacubex/mihomo/tunnel"
)

// Tor egress (1.7.3): while the session override carries the Tor
// marker (written by the Tor page only after Tor is up and its exit
// has been verified), the parsed config is rewritten so the
// tunnel's only way out is the local Tor SOCKS listener:
//
//   - a socks5 proxy pointing at 127.0.0.1:<tor port> (UDP off —
//     Tor carries TCP only, so UDP is dropped, never sent direct),
//   - mode forced to global,
//   - the GLOBAL selector reduced to that one proxy (replaced when
//     the profile defines GLOBAL, appended when it does not), so
//     the selector's default and every remembered selection can
//     only ever resolve to Tor while armed.
//
// DNS is rewritten too (1.7.26 #11): fake-ip answers already ride
// the SOCKS connection to Tor, but everything the core resolves
// itself — fake-ip-filter hits, non-A/AAAA queries, redir-host /
// normal mode, a respect-rules preset pointing at DIRECT or a
// subscription node — used to go to whatever plaintext or system
// resolver the profile carried, outside Tor. While armed, every
// resolver list becomes DoH and respect-rules routes the dial
// through GLOBAL, which at that moment contains TUXUN-TOR alone.
//
// Background traffic is rewritten too (1.7.39 #169): the profile's
// proxy groups and providers stay in the config while armed, and
// mihomo would otherwise keep health-checking subscription nodes
// and re-downloading HTTP providers on their intervals — dials the
// core makes itself, outside the tunnel, exposing the real IP to
// the node/provider operator. While armed, group health checks are
// parked (interval pushed to a year, lazy on: deleting the
// interval would let mihomo's 300s auto-check default back in),
// provider health checks are switched off, and HTTP provider
// downloads are routed through the Tor proxy itself, so the
// initial fetch on load and every periodic refresh exit via Tor
// instead of direct.
//
// The profile on disk is never touched: the rewrite happens on the
// in-memory RawConfig of each load, so disarming the marker and
// reloading restores the previous behaviour exactly.

const torProxyName = "TUXUN-TOR"
const defaultTorSocksPort = 19050

type torEgressMarker struct {
	Enabled   bool `json:"enabled"`
	SocksPort int  `json:"socks-port"`
}

func readTorEgressMarker() (torEgressMarker, bool) {
	var root struct {
		Tor *torEgressMarker `json:"tuxundl-tor"`
	}
	if err := json.NewDecoder(strings.NewReader(ReadOverride(OverrideSlotSession))).Decode(&root); err != nil || root.Tor == nil {
		return torEgressMarker{}, false
	}

	return *root.Tor, true
}

// TorEgressArmed reports whether the current session override arms
// Tor egress (used by the selector guard in native/tunnel.go).
func TorEgressArmed() bool {
	marker, ok := readTorEgressMarker()
	return ok && marker.Enabled
}

// TorProxyName is the name of the injected Tor egress proxy.
func TorProxyName() string { return torProxyName }

func patchTorEgress(cfg *config.RawConfig, _ string) error {
	marker, ok := readTorEgressMarker()
	if !ok || !marker.Enabled {
		return nil
	}

	port := marker.SocksPort
	if port < 1 || port > 65535 {
		port = defaultTorSocksPort
	}

	torProxy := map[string]any{
		"name":   torProxyName,
		"type":   "socks5",
		"server": "127.0.0.1",
		"port":   port,
		"udp":    false,
	}

	proxies := make([]map[string]any, 0, len(cfg.Proxy)+1)
	proxies = append(proxies, torProxy)
	for _, proxy := range cfg.Proxy {
		if name, _ := proxy["name"].(string); name == torProxyName {
			continue // never keep a profile proxy under our name
		}
		proxies = append(proxies, proxy)
	}
	cfg.Proxy = proxies

	found := false
	for _, group := range cfg.ProxyGroup {
		if name, _ := group["name"].(string); name == "GLOBAL" {
			group["type"] = "select"
			group["proxies"] = []string{torProxyName}
			found = true
		}
	}
	if !found {
		cfg.ProxyGroup = append(cfg.ProxyGroup, map[string]any{
			"name":    "GLOBAL",
			"type":    "select",
			"proxies": []string{torProxyName},
		})
	}

	cfg.Mode = T.Global

	patchTorBackgroundTraffic(cfg)
	patchTorDns(cfg)

	log.Infoln("Tor egress armed: tunnel exits via %s (socks5 127.0.0.1:%d)", torProxyName, port)

	return nil
}

// DoH endpoints by IP literal: no hostname means the bootstrap
// (default-nameserver) resolver is never queried for them, so no
// plaintext query leaves the device even to find the DoH server.
// Both certificates carry the IP as a SAN.
var torDoHServers = []string{
	"https://8.8.8.8/dns-query",
	"https://1.1.1.1/dns-query",
}

func patchTorDns(cfg *config.RawConfig) {
	wasEnabled := cfg.DNS.Enable

	// Rewrite through the JSON form (the same keys the override
	// pipeline already round-trips) so every resolver list —
	// including ones this package never touches elsewhere, like
	// direct-nameserver — is covered without depending on struct
	// field spellings.
	raw, err := json.Marshal(cfg.DNS)
	if err != nil {
		log.Warnln("Tor DNS rewrite: marshal: %s", err.Error())
		return
	}
	var dns map[string]any
	if err := json.Unmarshal(raw, &dns); err != nil {
		log.Warnln("Tor DNS rewrite: unmarshal: %s", err.Error())
		return
	}

	dns["enable"] = true
	dns["nameserver"] = torDoHServers
	dns["fallback"] = torDoHServers
	// proxy-server-nameserver must be non-empty under
	// respect-rules; DoH keeps node-hostname queries encrypted
	// (the only proxy dialed while armed is 127.0.0.1 anyway).
	dns["proxy-server-nameserver"] = torDoHServers
	dns["direct-nameserver"] = torDoHServers
	// Bootstrap only: never queried while armed (every list
	// above is IP-literal DoH), but pinned so a profile's
	// plaintext defaults cannot be picked up by any path.
	dns["default-nameserver"] = []string{"8.8.8.8", "1.1.1.1"}
	// Per-domain policy could pin a domain to a plaintext or
	// direct resolver; while armed there is exactly one way out.
	delete(dns, "nameserver-policy")
	delete(dns, "proxy-server-nameserver-policy")
	delete(dns, "direct-nameserver-follow-policy")
	// DNS dials follow the tunnel: Global mode + GLOBAL reduced
	// to TUXUN-TOR means they exit through Tor.
	dns["respect-rules"] = true
	// HTTP/3 is UDP/QUIC; Tor carries TCP only.
	dns["prefer-h3"] = false

	out, err := json.Marshal(dns)
	if err != nil {
		log.Warnln("Tor DNS rewrite: remarshal: %s", err.Error())
		return
	}
	// Zero first: unmarshalling only sets keys that are present,
	// so the policy lists deleted above would otherwise survive
	// in the struct.
	cfg.DNS = config.RawDNS{}
	if err := json.Unmarshal(out, &cfg.DNS); err != nil {
		log.Warnln("Tor DNS rewrite: apply: %s", err.Error())
		return
	}

	// patchDns runs after this and would append system:// —
	// the system resolver must not be consulted while armed.
	// (Enabling DNS above also keeps patchDns from resetting
	// the whole block to the plaintext defaults.)
	cfg.ClashForAndroid.AppendSystemDNS = false

	// A profile with DNS off would have received patchDns's
	// fake-ip defaults; replicate them so enabling DNS here
	// does not silently change the enhanced mode. An enabled
	// profile keeps its own mode (fake-ip included) untouched.
	if !wasEnabled {
		cfg.DNS.EnhancedMode = C.DNSFakeIP
		if cfg.DNS.FakeIPRange == "" {
			cfg.DNS.FakeIPRange = defaultFakeIPRange
		}
		if len(cfg.DNS.FakeIPFilter) == 0 {
			cfg.DNS.FakeIPFilter = defaultFakeIPFilter
		}
	}
}

// patchTorBackgroundTraffic parks every core-initiated background
// dial that would otherwise bypass Tor while egress is armed
// (audit #169). In-memory only, like the rest of patchTorEgress:
// disarming and reloading restores the profile's own intervals.
func patchTorBackgroundTraffic(cfg *config.RawConfig) {
	// A year in seconds: effectively never within a Tor session,
	// without deleting the key (mihomo defaults auto-check groups
	// back to 300s when interval is absent/zero).
	const parkedInterval = 365 * 24 * 60 * 60

	for _, group := range cfg.ProxyGroup {
		if name, _ := group["name"].(string); name == "GLOBAL" {
			continue // already reduced to TUXUN-TOR alone above
		}
		group["interval"] = parkedInterval
		// Lazy: an untouched group runs no check at all. While
		// armed, global mode means these groups are never touched.
		group["lazy"] = true
	}

	for _, providers := range []map[string]map[string]any{cfg.ProxyProvider, cfg.RuleProvider} {
		for _, provider := range providers {
			// Provider health checks dial every node in the
			// provider directly; there is no way to route a
			// node test through Tor, so switch them off.
			if _, ok := provider["health-check"]; ok {
				// Replace rather than mutate: the nested value's
				// concrete map type depends on the YAML decoder,
				// and while armed nothing of it is needed.
				provider["health-check"] = map[string]any{"enable": false}
			}
			// HTTP provider downloads (initial fetch on load and
			// interval refreshes) go through the Tor proxy
			// instead of direct. File/inline providers read
			// local data and need no routing.
			if providerType, _ := provider["type"].(string); providerType == "http" {
				provider["proxy"] = torProxyName
			}
		}
	}
}

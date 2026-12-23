package config

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	P "path"
	"strings"

	"github.com/dlclark/regexp2"
	"github.com/klauspost/compress/zstd"

	"cfa/native/common"

	"github.com/metacubex/mihomo/common/utils"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/rules/bundle"
)

var processors = []processor{
	patchExternalController, // must before patchOverride, so we only apply ExternalController in Override settings
	patchOverride,
	patchTorEgress, // after patchOverride: reads the marker from the session override it just applied
	patchGeneral,
	patchProfile,
	patchDns,
	patchDnsAntiLeakPin,
	patchSniffer,
	patchTun,
	patchListeners,
	patchCnDirectProviders, // before patchProviders: its paths get rewritten like any provider's
	patchProviders,
	patchPruneBadProxies, // after patchProviders: provider paths are clamped, CN rules/providers exist
	validConfig,
}

type processor func(cfg *config.RawConfig, profileDir string) error

func patchOverride(cfg *config.RawConfig, _ string) error {
	if err := json.NewDecoder(strings.NewReader(ReadOverride(OverrideSlotPersist))).Decode(cfg); err != nil {
		log.Warnln("Apply persist override: %s", err.Error())
	}
	if err := json.NewDecoder(strings.NewReader(ReadOverride(OverrideSlotSession))).Decode(cfg); err != nil {
		log.Warnln("Apply session override: %s", err.Error())
	}

	return nil
}

func patchExternalController(cfg *config.RawConfig, _ string) error {
	cfg.ExternalController = ""
	cfg.ExternalControllerTLS = ""

	return nil
}

func patchGeneral(cfg *config.RawConfig, profileDir string) error {
	cfg.Interface = ""
	cfg.RoutingMark = 0
	if cfg.ExternalController != "" || cfg.ExternalControllerTLS != "" {
		cfg.ExternalUI = profileDir + "/ui"
	}

	return nil
}

func patchProfile(cfg *config.RawConfig, _ string) error {
	cfg.Profile.StoreSelected = false
	cfg.Profile.StoreFakeIP = true

	return nil
}

// patchDns fills the DNS gaps that used to send domestic traffic
// overseas in rule mode (1.7.49), on top of the long-standing
// wholesale defaults for profiles with DNS off:
//
//   - enhanced-mode: a subscription that enables DNS but writes
//     normal (or writes nothing, which mihomo defaults to
//     redir-host) left connections without a domain for the CN
//     rules to match, or dependent on the mapping table. Normal
//     and unwritten both become fake-ip, merging the built-in
//     fake-ip-filter defaults into whatever the profile carries.
//     An explicitly written redir-host/fake-ip keeps the
//     profile's choice, and an enhanced-mode the user set in the
//     override is always respected. Telling "unwritten" from
//     "explicit redir-host" takes the raw texts: the parsed
//     struct holds redir-host for both (DefaultRawConfig), so
//     config.yaml and the override JSON are checked for the key.
//   - direct-nameserver: empty becomes domestic DoH (the same
//     endpoints as the anti-leak preset), so a DIRECT connection
//     resolves through a domestic resolver and lands on a
//     domestic CDN address instead of whatever overseas
//     nameserver the subscription carries. A profile value is
//     never overwritten; Tor-armed loads already carry the Tor
//     DoH list here, so they are untouched. CustomDns comments
//     the profile's direct-nameserver out while custom DNS or
//     anti-leak owns DNS -- filling it back does not fight
//     anti-leak: respect-rules governs the plain nameserver
//     dials (and patchDnsAntiLeakPin pins those to the MATCH
//     proxy), while direct-nameserver only resolves for DIRECT
//     egress, which is exactly the domestic-direct path.
//   - nameserver-policy is deliberately not forced: anti-leak
//     pinning does not cover policy servers, so a forced domestic
//     policy would resolve domestic names direct under a switch
//     that promises DNS through the proxy, and direct-nameserver
//     already covers the direct-egress resolution that matters.
func patchDns(cfg *config.RawConfig, profileDir string) error {
	if !cfg.DNS.Enable {
		cfg.DNS = config.DefaultRawConfig().DNS
		cfg.DNS.Enable = true
		cfg.DNS.NameServer = defaultNameServers
		cfg.DNS.EnhancedMode = C.DNSFakeIP
		cfg.DNS.FakeIPRange = defaultFakeIPRange
		cfg.DNS.FakeIPFilter = defaultFakeIPFilter
		cfg.DNS.DirectNameServer = defaultDirectNameServers

		cfg.ClashForAndroid.AppendSystemDNS = true
	} else {
		if !overrideSetsDnsKey("enhanced-mode") &&
			(cfg.DNS.EnhancedMode == C.DNSNormal ||
				(cfg.DNS.EnhancedMode == C.DNSMapping &&
					!profileWritesEnhancedMode(profileDir))) {
			cfg.DNS.EnhancedMode = C.DNSFakeIP
			if cfg.DNS.FakeIPRange == "" {
				cfg.DNS.FakeIPRange = defaultFakeIPRange
			}
			// Merge, never overwrite. Only in blacklist mode:
			// in whitelist mode extra entries would widen what
			// gets a fake IP, and in rule mode the entries are
			// rules, where a bare domain pattern would not parse.
			if cfg.DNS.FakeIPFilterMode == C.FilterBlackList {
				cfg.DNS.FakeIPFilter = mergeStringList(
					cfg.DNS.FakeIPFilter, defaultFakeIPFilter)
			}
		}

		if len(cfg.DNS.DirectNameServer) == 0 {
			cfg.DNS.DirectNameServer = defaultDirectNameServers
		}
	}

	if cfg.ClashForAndroid.AppendSystemDNS {
		cfg.DNS.NameServer = append(cfg.DNS.NameServer, "system://")
	}

	return nil
}

// mergeStringList returns base with every entry of extra that is
// not already present appended, order preserved.
func mergeStringList(base, extra []string) []string {
	seen := make(map[string]bool, len(base))
	for _, entry := range base {
		seen[entry] = true
	}

	merged := append([]string{}, base...)
	for _, entry := range extra {
		if !seen[entry] {
			seen[entry] = true
			merged = append(merged, entry)
		}
	}

	return merged
}

// overrideSetsDnsKey reports whether either override slot carries
// dns.<key> explicitly. The Kotlin model serialises with
// encodeDefaults=false, so a key the user never touched is absent
// rather than present-but-default.
func overrideSetsDnsKey(key string) bool {
	for _, slot := range []OverrideSlot{OverrideSlotPersist, OverrideSlotSession} {
		var root struct {
			DNS map[string]json.RawMessage `json:"dns"`
		}
		if err := json.NewDecoder(strings.NewReader(ReadOverride(slot))).Decode(&root); err != nil {
			continue
		}
		if _, ok := root.DNS[key]; ok {
			return true
		}
	}

	return false
}

// profileConfigText reads the profile's config.yaml for the raw
// key-presence checks below. "" on any trouble, which the callers
// treat as "key not written" -- the safe direction for both
// (fake-ip on, sniffer on) is the 1.7.49 default anyway, and an
// unreadable config fails the load elsewhere.
func profileConfigText(profileDir string) string {
	data, err := os.ReadFile(P.Join(profileDir, "config.yaml"))
	if err != nil {
		return ""
	}

	return string(data)
}

// profileWritesEnhancedMode reports whether config.yaml mentions
// enhanced-mode at all (block or flow style). A comment mentioning
// it counts as written: keeping redir-host then is the safe side.
func profileWritesEnhancedMode(profileDir string) bool {
	return strings.Contains(profileConfigText(profileDir), "enhanced-mode")
}

// patchSniffer turns the sniffer on with mihomo's example defaults
// when neither the profile nor the user configured it (1.7.49).
// Without it, a pure-IP connection (an app with its own DoH or a
// hardcoded address) carries no domain for the CN rules and falls
// to the subscription MATCH; sniffing HTTP/TLS/QUIC restores the
// domain so domestic destinations can still go direct. It only
// restores names -- global/direct/Tor mode semantics are unchanged.
//
// An explicit enable:false, in the profile's sniffer section or in
// either override slot, is respected. The parsed struct cannot
// tell "unconfigured" from "only enable:false written"
// (DefaultRawConfig seeds Enable=false with the other defaults),
// so the raw texts are checked. Partial configuration without an
// enable key (say only skip-domain) counts as unconfigured and is
// kept: existing sniff entries and skip domains are merged with,
// never overwritten. ForceDnsMapping/ParsePureIp/OverrideDest keep
// their parsed values (mihomo defaults all true; an explicitly
// written false stays false).
func patchSniffer(cfg *config.RawConfig, profileDir string) error {
	if cfg.Sniffer.Enable {
		return nil
	}
	if snifferExplicitlyDisabled(profileDir) {
		return nil
	}

	cfg.Sniffer.Enable = true

	if len(cfg.Sniffer.Sniff) == 0 {
		overrideDest := true
		cfg.Sniffer.Sniff = map[string]config.RawSniffingConfig{
			"HTTP": {
				Ports:        []string{"80", "8080-8880"},
				OverrideDest: &overrideDest,
			},
			"TLS":  {Ports: []string{"443", "8443"}},
			"QUIC": {Ports: []string{"443", "8443"}},
		}
	}

	cfg.Sniffer.SkipDomain = mergeStringList(
		cfg.Sniffer.SkipDomain,
		[]string{"Mijia Cloud", "+.push.apple.com"},
	)

	return nil
}

// snifferExplicitlyDisabled reports an explicit sniffer
// enable:false in either override slot or in config.yaml's
// top-level sniffer section (block or flow style). A comment
// inside the section containing the same text also counts --
// leaving the sniffer off is the safe side of that ambiguity.
func snifferExplicitlyDisabled(profileDir string) bool {
	for _, slot := range []OverrideSlot{OverrideSlotPersist, OverrideSlotSession} {
		var root struct {
			Sniffer struct {
				Enable *bool `json:"enable"`
			} `json:"sniffer"`
		}
		if err := json.NewDecoder(strings.NewReader(ReadOverride(slot))).Decode(&root); err != nil {
			continue
		}
		if root.Sniffer.Enable != nil && !*root.Sniffer.Enable {
			return true
		}
	}

	inSniffer := false
	for _, line := range strings.Split(profileConfigText(profileDir), "\n") {
		trimmed := strings.TrimSpace(line)
		if !inSniffer {
			if strings.HasPrefix(line, "sniffer:") ||
				strings.HasPrefix(line, "\"sniffer\":") {
				inSniffer = true
				if snifferEnableFalse(trimmed) {
					return true
				}
			}
			continue
		}

		// The section ends at the next top-level key.
		if line != "" && !strings.HasPrefix(line, " ") &&
			!strings.HasPrefix(line, "\t") && !strings.HasPrefix(line, "#") {
			break
		}
		if snifferEnableFalse(trimmed) {
			return true
		}
	}

	return false
}

func snifferEnableFalse(text string) bool {
	compact := strings.ReplaceAll(text, " ", "")
	compact = strings.ReplaceAll(compact, "\t", "")

	return strings.Contains(compact, "enable:false")
}

// patchDnsAntiLeakPin keeps DNS server traffic out of the built-in
// CN direct rules while DNS anti-leak is on (#8).
//
// Anti-leak writes respect-rules=true into the persist override, so
// the core dials nameservers through the routing rules. The CN
// direct block spliced into config.yaml sits ahead of the
// subscription's rules, and a plain domestic nameserver (the
// custom-DNS case, e.g. 223.5.5.5) or a preset DoH host
// (dns.alidns.com, doh.pub) matches it — the query then goes direct
// under a switch that claims anti-leak. Pinning each nameserver to
// the profile's MATCH target (the "#proxy" fragment mihomo's
// parseNameServer already understands) sends the dial to that
// proxy/group directly, bypassing rule matching entirely, so the
// CN block can never claim it.
//
// Why not GLOBAL: verified against the bundled mihomo source
// (config.parseProxies) — the built-in GLOBAL selector's member
// list starts with DIRECT and its default selection is empty, so
// selectedProxy falls back to the first member, DIRECT, unless the
// user has explicitly picked a GLOBAL node. An exception rule to
// GLOBAL would silently stay direct for exactly the users who
// never touched global mode: a fake fix. The MATCH target is the
// egress the profile itself chose for everything else, which is
// what anti-leak promises. When there is no reliable target
// (MATCH,DIRECT / no MATCH / MATCH,GLOBAL / unknown name) nothing
// is pinned and a warning is logged; the settings UI subtitle is
// the place to disclose that case (reported to the coordinator,
// strings are not this batch's file surface).
//
// Scope guards: only in rule mode (global/direct mode already
// decides DNS egress as a whole), only when respect-rules is on
// (anti-leak's preset signal; a hand-set respect-rules gets the
// same protection), never while Tor egress is armed (its DNS
// rewrite owns the servers then), and never for
// proxy-server-nameserver / default-nameserver, which must stay
// direct so node domains can resolve without the tunnel.
// nameserver-policy servers are not pinned (their values live in
// an ordered map this processor does not rewrite); that residue
// is tracked with the policy-coverage audit item.
func patchDnsAntiLeakPin(cfg *config.RawConfig, _ string) error {
	if !cfg.DNS.Enable || !cfg.DNS.RespectRules {
		return nil
	}
	if cfg.Mode.String() != "rule" {
		return nil
	}
	if TorEgressArmed() {
		return nil
	}

	target := matchRuleTarget(cfg)
	if target == "" {
		log.Warnln("DNS anti-leak pin skipped: no reliable MATCH proxy target, DNS servers may still match CN direct rules")

		return nil
	}

	cfg.DNS.NameServer = pinNameServers(cfg.DNS.NameServer, target)
	cfg.DNS.Fallback = pinNameServers(cfg.DNS.Fallback, target)

	return nil
}

// matchRuleTarget returns the profile's MATCH rule target when it
// names a real proxy or group other than a built-in direct/reject
// action or GLOBAL (whose default selection is DIRECT, see
// patchDnsAntiLeakPin). "" means no reliable proxy egress exists.
func matchRuleTarget(cfg *config.RawConfig) string {
	names := map[string]bool{}
	for _, proxy := range cfg.Proxy {
		if name, ok := proxy["name"].(string); ok {
			names[name] = true
		}
	}
	for _, group := range cfg.ProxyGroup {
		if name, ok := group["name"].(string); ok {
			names[name] = true
		}
	}

	for _, rule := range cfg.Rule {
		parts := strings.Split(rule, ",")
		if len(parts) < 2 || strings.TrimSpace(parts[0]) != "MATCH" {
			continue
		}

		target := strings.TrimSpace(parts[1])
		// A target containing fragment syntax cannot survive the
		// "#proxy" encoding parseNameServer splits on.
		if target == "" || strings.ContainsAny(target, "&#=") {
			return ""
		}
		switch strings.ToUpper(target) {
		case "DIRECT", "REJECT", "REJECT-DROP", "COMPATIBLE", "PASS", "PASS-RULE", "GLOBAL":
			return ""
		}
		if !names[target] {
			return ""
		}

		return target
	}

	return ""
}

func pinNameServers(servers []string, target string) []string {
	// Fragment-encode the two characters that would otherwise
	// change meaning on the way through url.Parse in
	// parseNameServer; it decodes them back to the exact name.
	encoded := strings.NewReplacer("%", "%25", " ", "%20").Replace(target)

	pinned := make([]string, len(servers))
	for i, server := range servers {
		pinned[i] = pinNameServer(server, encoded)
	}

	return pinned
}

func pinNameServer(server string, encodedTarget string) string {
	trimmed := strings.TrimSpace(server)
	if trimmed == "" {
		return server
	}

	// Schemes whose dial does not go through the proxy dialer, or
	// that already name their egress (tailscale/easytier), are
	// left exactly as written.
	lower := strings.ToLower(trimmed)
	for _, scheme := range []string{"system://", "dhcp://", "rcode://", "ts://", "tailscale://", "et://", "easytier://"} {
		if strings.HasPrefix(lower, scheme) {
			return server
		}
	}

	if hash := strings.Index(trimmed, "#"); hash >= 0 {
		fragment := trimmed[hash+1:]

		// A bare fragment segment is an existing proxy pin chosen
		// by the user/profile; respect it. Parameter-only
		// fragments (skip-cert-verify=true etc.) get the pin
		// appended as another segment.
		for _, segment := range strings.Split(fragment, "&") {
			if segment != "" && !strings.Contains(segment, "=") {
				return server
			}
		}
		if fragment == "" {
			return trimmed + encodedTarget
		}

		return trimmed + "&" + encodedTarget
	}

	return trimmed + "#" + encodedTarget
}

func patchTun(cfg *config.RawConfig, _ string) error {
	cfg.Tun.Enable = false
	cfg.Tun.AutoRoute = false
	cfg.Tun.AutoDetectInterface = false
	return nil
}

func patchListeners(cfg *config.RawConfig, _ string) error {
	newListeners := make([]map[string]any, 0, len(cfg.Listeners))
	for _, mapping := range cfg.Listeners {
		if proxyType, existType := mapping["type"].(string); existType {
			switch proxyType {
			case "tproxy", "redir", "tun":
				continue // remove those listeners which is not supported
			}
		}
		newListeners = append(newListeners, mapping)
	}
	cfg.Listeners = newListeners
	return nil
}

// patchCnDirectProviders defines the two file rule-providers behind
// the built-in mainland-China direct rules (1.7.25). The .mrs files
// are byte-identical to geo/geosite/cn.mrs and geo/geoip/cn.mrs
// inside the bundled BundleMRS.7z, so since 1.7.45 they are no
// longer shipped a second time as APK assets: ensureCnMrsFiles
// extracts them from the bundle next to the profile's other
// providers before validation. The RULE-SET lines themselves are
// spliced into config.yaml by the Kotlin side, after the user's
// custom rules.
//
// Fail-soft (#19): the spliced RULE-SET lines reference both
// providers by name, and mihomo fails the whole parse on an
// undefined rule-set — so the providers must always be defined.
// When either file is missing or fails validation (extraction
// failed, truncated/corrupt file, a validation parse of a profile
// that never carried the rules), both are defined as empty inline
// providers instead: they match nothing, CN direct degrades to
// off, and the profile still loads.
func patchCnDirectProviders(cfg *config.RawConfig, profileDir string) error {
	files := map[string]struct {
		behavior     string
		behaviorByte byte
		file         string
		bundlePath   string
	}{
		// behaviorByte mirrors mihomo's RuleBehavior.Byte() as
		// written into the .mrs header: domain=0, ipcidr=1.
		"tuxundl-cn-domain": {"domain", 0, "geosite-cn.mrs", "geo/geosite/cn.mrs"},
		"tuxundl-cn-ip":     {"ipcidr", 1, "geoip-cn.mrs", "geo/geoip/cn.mrs"},
	}

	ensureCnMrsFiles(profileDir, files)

	usable := true
	for _, spec := range files {
		path := P.Join(profileDir, "providers", "tuxundl-cn", spec.file)

		if err := validateCnMrsFile(path, spec.behaviorByte); err != nil {
			// All or nothing: the injected rules reference both
			// providers, so a half-working pair would silently
			// direct only domains or only IPs.
			log.Warnln("CN direct rule set %s unusable (%s), defining empty inline providers", spec.file, err)
			usable = false
			break
		}
	}

	if cfg.RuleProvider == nil {
		cfg.RuleProvider = map[string]map[string]any{}
	}

	for name, spec := range files {
		if usable {
			cfg.RuleProvider[name] = map[string]any{
				"type":     "file",
				"behavior": spec.behavior,
				"format":   "mrs",
				"path":     "tuxundl-cn/" + spec.file,
			}
		} else {
			cfg.RuleProvider[name] = map[string]any{
				"type":     "inline",
				"behavior": spec.behavior,
				"payload":  []string{},
			}
		}
	}

	injectCnDirectRulesFallback(cfg)

	return nil
}

// cnDirectSuffixes mirrors CN_DIRECT_SUFFIXES in
// service/.../util/CnDirect.kt entry for entry (119 suffixes,
// 1.7.49) -- keep the two in step. The Kotlin side splices these
// into config.yaml after the user's custom rules; this copy only
// fires through injectCnDirectRulesFallback when that splice did
// not happen.
var cnDirectSuffixes = []string{
	// Douyin / ByteDance
	"douyin.com", "amemv.com", "snssdk.com", "byteimg.com",
	"bytedance.com", "toutiao.com", "ixigua.com", "pstatp.com",
	"iesdouyin.com", "douyinpic.com", "douyincdn.com", "douyinstatic.com",
	"zjcdn.com", "bdurl.net", "volcanocdn.com", "bytecdn.cn",
	"volcengine.com", "feishu.cn",
	// Pinduoduo
	"pinduoduo.com", "yangkeduo.com", "pddpic.com", "ykdimg.com",
	// Tencent
	"qq.com", "qpic.cn", "gtimg.com", "tenpay.com",
	"myqcloud.com", "tencent.com", "tencentcloud.com",
	// Alibaba
	"taobao.com", "tmall.com", "alipay.com", "alicdn.com",
	"aliyuncs.com", "alibaba.com", "aliyun.com", "1688.com",
	"cainiao.com", "youku.com", "ele.me", "fliggy.com",
	"goofish.com",
	// Meituan
	"meituan.com", "meituan.net", "dianping.com", "dpfile.com",
	"sankuai.com",
	// Kuaishou
	"kuaishou.com", "gifshow.com", "kwaicdn.com", "ksapisrv.com",
	// Bilibili
	"bilibili.com", "bilivideo.com", "bilivideo.cn", "hdslb.com",
	// JD
	"jd.com", "360buyimg.com", "jdcloud.com",
	// NetEase
	"163.com", "126.com", "126.net", "127.net",
	"netease.com",
	// Baidu
	"baidu.com", "bdstatic.com", "bcebos.com",
	// Xiaohongshu
	"xiaohongshu.com", "xhscdn.com",
	// Everyday mainland apps
	"weibo.com", "sina.com.cn", "zhihu.com", "iqiyi.com",
	"douban.com", "amap.com", "ctrip.com", "trip.com",
	"12306.cn", "didiglobal.com", "didistatic.com", "hellobike.com",
	"dewu.com", "poizon.com", "vip.com", "suning.com",
	"ly.com", "mafengwo.cn", "autohome.com.cn", "dongchedi.com",
	"lianjia.com", "ke.com", "58.com", "zhipin.com",
	"liepin.com", "zhaopin.com",
	// Media / carriers / banks
	"xuexi.cn", "cctv.com", "cntv.cn", "people.com.cn",
	"xinhuanet.com", "10086.cn", "10010.com", "189.cn",
	"chinamobile.com", "chinaunicom.com", "chinatelecom.com.cn", "icbc.com.cn",
	"ccb.com", "abchina.com", "boc.cn", "bankcomm.com",
	"unionpay.com", "95516.com",
	// Device makers / dev
	"mi.com", "xiaomi.com", "huawei.com", "vivo.com.cn",
	"oppo.com", "csdn.net", "gitee.com",
}

// injectCnDirectRulesFallback prepends the CN direct block to the
// parsed rules when the Kotlin splice is absent (1.7.49). The
// splice is skipped wholesale for a non-empty flow-style
// `rules: [...]` list -- and the user's custom rules are skipped
// with it, so prepending here cannot jump ahead of a user rule
// that actually made it into the config. It also covers the
// provider-dir failure skip: the explicit suffix layer then still
// routes domestic names direct even if both rule sets degraded to
// the empty inline providers above. When the splice did happen
// (the normal block-style path) the tuxundl-cn-domain rule is
// already present and nothing is duplicated. The cn-ip rule
// carries no no-resolve, same as the Kotlin block.
func injectCnDirectRulesFallback(cfg *config.RawConfig) {
	for _, rule := range cfg.Rule {
		parts := strings.Split(rule, ",")
		if len(parts) >= 2 &&
			strings.TrimSpace(parts[0]) == "RULE-SET" &&
			strings.TrimSpace(parts[1]) == "tuxundl-cn-domain" {
			return
		}
	}

	block := make([]string, 0, len(cnDirectSuffixes)+2)
	for _, suffix := range cnDirectSuffixes {
		block = append(block, "DOMAIN-SUFFIX,"+suffix+",DIRECT")
	}
	block = append(block,
		"RULE-SET,tuxundl-cn-domain,DIRECT",
		"RULE-SET,tuxundl-cn-ip,DIRECT",
	)

	cfg.Rule = append(block, cfg.Rule...)
	log.Infoln("CN direct rules injected by core fallback (profile rules were not spliced)")
}

// maxCnMrsBundleFile caps one extracted .mrs file. The real CN
// sets are ~533 KB and ~25 KB; anything far beyond that is not
// the file this code asked the bundle for.
const maxCnMrsBundleFile = 8 << 20

// cnMrsSourceMarker records which BundleMRS.7z the extracted CN
// files came from (size + mtime), so an app upgrade that replaces
// the bundle refreshes them on the next load instead of serving
// the previous bundle's data forever.
const cnMrsSourceMarker = ".bundle-source"

// ensureCnMrsFiles extracts the two CN .mrs files from the bundled
// BundleMRS.7z into profileDir/providers/tuxundl-cn/ when they are
// missing, fail validation, or were extracted from a different
// bundle than the one now on disk. Everything is fail-soft: any
// trouble is logged and left for the caller's validation to turn
// into the empty-inline-provider degradation, exactly as a
// missing asset copy behaved before 1.7.45. Existing files are
// only replaced by a fully written temp file rename, so a process
// death mid-extraction leaves the old pair intact.
func ensureCnMrsFiles(profileDir string, files map[string]struct {
	behavior     string
	behaviorByte byte
	file         string
	bundlePath   string
}) {
	dir := P.Join(profileDir, "providers", "tuxundl-cn")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		log.Warnln("CN direct rule set dir: %s", err)
		return
	}

	bundleStat, bundleErr := os.Stat(C.Path.BundleMRS())
	source := ""
	if bundleErr == nil {
		source = fmt.Sprintf("%d %d", bundleStat.Size(), bundleStat.ModTime().UnixNano())
	}

	fresh := bundleErr == nil
	if marker, err := os.ReadFile(P.Join(dir, cnMrsSourceMarker)); err != nil ||
		string(marker) != source {
		fresh = false
	}
	if fresh {
		for _, spec := range files {
			if err := validateCnMrsFile(P.Join(dir, spec.file), spec.behaviorByte); err != nil {
				fresh = false
				break
			}
		}
	}
	if fresh {
		return
	}
	if bundleErr != nil {
		log.Warnln("CN direct bundle unavailable: %s", bundleErr)
		return
	}

	for _, spec := range files {
		if err := extractCnMrsFromBundle(spec.bundlePath, P.Join(dir, spec.file)); err != nil {
			// Keep whatever pair is already on disk; validation
			// in the caller decides whether it is usable, and
			// the marker stays stale so the next load retries.
			log.Warnln("CN direct rule set %s extract: %s", spec.file, err)
			return
		}
	}

	if err := os.WriteFile(P.Join(dir, cnMrsSourceMarker), []byte(source), 0o600); err != nil {
		log.Warnln("CN direct source marker: %s", err)
	}
}

func extractCnMrsFromBundle(bundlePath string, target string) error {
	file, err := bundle.Open(bundlePath)
	if err != nil {
		return err
	}
	defer file.Close()

	temp := target + ".tmp"
	out, err := os.OpenFile(temp, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}

	written, copyErr := io.Copy(out, io.LimitReader(file, maxCnMrsBundleFile+1))
	closeErr := out.Close()
	if copyErr != nil {
		_ = os.Remove(temp)
		return copyErr
	}
	if closeErr != nil {
		_ = os.Remove(temp)
		return closeErr
	}
	if written == 0 || written > maxCnMrsBundleFile {
		_ = os.Remove(temp)
		return fmt.Errorf("extracted size %d out of bounds", written)
	}
	if err := os.Rename(temp, target); err != nil {
		_ = os.Remove(temp)
		return err
	}
	return nil
}

// maxCnMrsDecompressed caps the validation decompression below so a
// corrupt or hostile file cannot expand without bound. The real
// geosite/geoip CN sets decompress to a few MB.
const maxCnMrsDecompressed = 64 << 20

// validateCnMrsFile checks that path is a well-formed .mrs rule set
// for the expected behavior: a zstd stream whose decompressed
// header carries the MRSv1 magic and behavior byte mihomo's own
// parser requires, decompressing cleanly to the end (truncation
// and frame corruption surface as read errors). It deliberately
// does not build the rule strategy — mihomo parses the file again
// when the provider initialises, and an error there is logged with
// the provider left empty rather than failing the config, so this
// header-plus-integrity check is the part that keeps a bad file
// from ever being handed to the parser as a file provider.
func validateCnMrsFile(path string, behaviorByte byte) error {
	file, err := os.Open(path)
	if err != nil {
		return err
	}
	defer file.Close()

	reader, err := zstd.NewReader(file)
	if err != nil {
		return err
	}
	defer reader.Close()

	// Header layout mirrors mihomo rules/provider rulesMrsParse:
	// magic "MRS\x01", one behavior byte, int64 rule count, then an
	// int64 extra length followed by that many reserved bytes.
	var header [4]byte
	if _, err := io.ReadFull(reader, header[:]); err != nil {
		return err
	}
	if header != [4]byte{'M', 'R', 'S', 1} {
		return errors.New("invalid mrs magic")
	}

	var behavior [1]byte
	if _, err := io.ReadFull(reader, behavior[:]); err != nil {
		return err
	}
	if behavior[0] != behaviorByte {
		return fmt.Errorf("mrs behavior %d, want %d", behavior[0], behaviorByte)
	}

	var count, extra int64
	if err := binary.Read(reader, binary.BigEndian, &count); err != nil {
		return err
	}
	if count < 0 {
		return errors.New("mrs rule count is negative")
	}
	if err := binary.Read(reader, binary.BigEndian, &extra); err != nil {
		return err
	}
	if extra < 0 || extra > maxCnMrsDecompressed {
		return errors.New("mrs extra length is invalid")
	}
	if _, err := io.CopyN(io.Discard, reader, extra); err != nil {
		return err
	}

	written, err := io.Copy(io.Discard, io.LimitReader(reader, maxCnMrsDecompressed+1))
	if err != nil {
		return err
	}
	if written > maxCnMrsDecompressed {
		return errors.New("mrs decompressed size over limit")
	}

	return nil
}

func patchProviders(cfg *config.RawConfig, profileDir string) error {
	forEachProviders(cfg, func(index int, total int, key string, provider map[string]any, prefix string) {
		path, _ := provider["path"].(string)
		if len(path) > 0 {
			path = common.ResolveAsRoot(path)
		} else if url, ok := provider["url"].(string); ok {
			path = prefix + "/" + utils.MakeHash([]byte(url)).String() // same as C.GetPathByHash
		} else {
			return // both path and url are empty, maybe inline provider
		}
		provider["path"] = profileDir + "/providers/" + path
	})

	return nil
}

func validConfig(cfg *config.RawConfig, _ string) error {
	if len(cfg.Proxy) == 0 && len(cfg.ProxyProvider) == 0 {
		return errors.New("这个订阅里没有节点（缺少 proxies 或 proxy-providers），链接可能不对或已过期，请到机场后台重新复制订阅链接再试")
	}

	if _, err := regexp2.Compile(cfg.ClashForAndroid.UiSubtitlePattern, 0); err != nil {
		return fmt.Errorf("compile ui-subtitle-pattern: %s", err.Error())
	}

	return nil
}

func process(cfg *config.RawConfig, profileDir string) error {
	for _, p := range processors {
		if err := p(cfg, profileDir); err != nil {
			return err
		}
	}

	return nil
}

package config

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"sort"
	"strconv"
	"strings"
	"unicode/utf8"

	"github.com/metacubex/mihomo/common/convert"
	"github.com/metacubex/mihomo/common/yaml"
	"github.com/metacubex/mihomo/log"
)

// Subscription format sniffing (1.7.50). Panels hand out far more
// than Clash YAML: base64 node strings, plain URI lists, sing-box
// JSON and Surge/Quantumult X configs are all common, and the old
// chain fed every body straight to the mihomo YAML parser, so all
// of those failed to import. normalizeSubscription runs after the
// download and before config.yaml is replaced: a body that already
// is a Clash config passes through byte for byte (the old chain,
// including age-encrypted configs), anything else is converted to
// a standard block-style YAML config (proxies + a manual select
// group + a url-test group + a MATCH rule) that the rest of the
// pipeline — provider handling, custom-rule splicing, CN-direct
// injection — already understands. Conversion only fails when it
// produces zero nodes; individual unconvertible entries are
// skipped and counted in the log.

const (
	manualGroupName = "节点选择"
	autoGroupName   = "自动测速"
	ageArmorHeader  = "-----BEGIN AGE ENCRYPTED FILE-----"
)

// normalizeSubscription sniffs one downloaded subscription body.
// changed=false means data is returned untouched (Clash YAML or an
// age-encrypted config). A non-nil error is already human-readable
// and never contains the subscription URL.
func normalizeSubscription(data []byte) (out []byte, changed bool, err error) {
	return normalizeSubscriptionDepth(data, 0)
}

func normalizeSubscriptionDepth(data []byte, depth int) ([]byte, bool, error) {
	trimmed := bytes.TrimSpace(bytes.TrimPrefix(data, []byte{0xEF, 0xBB, 0xBF}))

	if len(trimmed) == 0 {
		return nil, false, fmt.Errorf("下载到的内容是空的，链接可能已失效，请到机场后台重新复制订阅链接")
	}

	// age-encrypted configs decrypt inside mihomo's
	// UnmarshalRawConfig; sniffing must not mistake the armor for
	// a base64 node string and rewrite it.
	if bytes.HasPrefix(trimmed, []byte(ageArmorHeader)) {
		return data, false, nil
	}

	if looksLikeHTML(trimmed) {
		return nil, false, fmt.Errorf("服务器返回的是网页，不是订阅内容。链接可能已过期、需要登录，或流量已用完，请到机场后台重新复制订阅链接")
	}

	// Clash YAML (or JSON, a YAML subset) with proxies or
	// proxy-providers: old chain, untouched. A bare YAML list of
	// proxy maps is converted so it gains groups and rules.
	var yamlErr error
	var top any
	if err := yaml.Unmarshal(trimmed, &top); err != nil {
		yamlErr = err
	} else {
		switch value := top.(type) {
		case map[string]any:
			if hasClashProxies(value) {
				return data, false, nil
			}
		case []any:
			if proxies := proxyMapsFromList(value); len(proxies) > 0 {
				return buildConvertedConfig(proxies, 0)
			}
		}
	}

	// sing-box JSON.
	if trimmed[0] == '{' {
		if proxies, skipped, found := convertSingBox(trimmed); found {
			if len(proxies) == 0 {
				return nil, false, fmt.Errorf("这是 sing-box 格式的订阅，但里面的 %d 个节点都无法转换，请换用 Clash/mihomo 格式的订阅链接", skipped)
			}
			return buildConvertedConfig(proxies, skipped)
		}
	}

	// Surge [Proxy] / Quantumult X server_local.
	if proxies, skipped, found := convertSurgeLike(string(trimmed)); found {
		if len(proxies) == 0 {
			return nil, false, fmt.Errorf("这是 Surge/Quantumult X 格式的订阅，但里面的 %d 个节点都无法转换，请换用 Clash/mihomo 格式的订阅链接", skipped)
		}
		return buildConvertedConfig(proxies, skipped)
	}

	// Base64 node strings and plain URI lists (vmess/vless/trojan/
	// ss/ssr/hysteria/hysteria2/tuic/anytls/socks/http/...).
	// ConvertsV2Ray decodes a whole-body base64 itself and skips
	// lines it cannot parse.
	if proxies, err := convert.ConvertsV2Ray(trimmed); err == nil && len(proxies) > 0 {
		return buildConvertedConfig(proxies, 0)
	}

	// A base64 wrapper around one of the formats above (some
	// panels base64 the whole Surge/sing-box/YAML config).
	if depth == 0 {
		if decoded, ok := decodeBase64Body(trimmed); ok {
			if out, _, err := normalizeSubscriptionDepth(decoded, depth+1); err == nil {
				return out, true, nil
			}
		}
	}

	if yamlErr != nil && looksLikeYAML(trimmed) {
		return nil, false, humanizeYAMLError(yamlErr)
	}

	return nil, false, fmt.Errorf("无法识别这份订阅的格式，里面没有可用的节点。请确认链接是机场的订阅链接，或在机场后台换用 Clash/mihomo 格式的链接")
}

// hasClashProxies reports whether a parsed top-level mapping is a
// Clash config the old chain can take as-is.
func hasClashProxies(top map[string]any) bool {
	if proxies, ok := top["proxies"].([]any); ok && len(proxies) > 0 {
		return true
	}
	if providers, ok := top["proxy-providers"].(map[string]any); ok && len(providers) > 0 {
		return true
	}
	return false
}

// proxyMapsFromList extracts proxy maps from a bare YAML list.
func proxyMapsFromList(list []any) []map[string]any {
	proxies := make([]map[string]any, 0, len(list))
	for _, item := range list {
		proxy, ok := item.(map[string]any)
		if !ok {
			continue
		}
		if _, hasType := proxy["type"]; !hasType {
			continue
		}
		proxies = append(proxies, proxy)
	}
	return proxies
}

// looksLikeHTML reports whether the body is a web page (login or
// error page) rather than subscription content.
func looksLikeHTML(trimmed []byte) bool {
	if len(trimmed) == 0 || trimmed[0] != '<' {
		return false
	}
	head := trimmed
	if len(head) > 1024 {
		head = head[:1024]
	}
	lower := strings.ToLower(string(head))
	for _, marker := range []string{"<!doctype", "<html", "<head", "<body", "<title", "<meta", "<script", "<div", "<span", "<p>", "<p "} {
		if strings.Contains(lower, marker) {
			return true
		}
	}
	return false
}

// looksLikeYAML is a weak shape check used only to decide whether
// a YAML syntax error is the most helpful explanation to show.
func looksLikeYAML(trimmed []byte) bool {
	text := string(trimmed)
	return strings.Contains(text, "proxies:") ||
		strings.Contains(text, "proxy-providers:") ||
		strings.Contains(text, "proxy-groups:") ||
		strings.Contains(text, "rules:")
}

// decodeBase64Body decodes a whole-body base64 blob (standard or
// URL alphabet, padding optional, whitespace ignored). It only
// succeeds when the result is printable text, so binary bodies
// never recurse.
func decodeBase64Body(trimmed []byte) ([]byte, bool) {
	compact := strings.Map(func(r rune) rune {
		if r == ' ' || r == '\t' || r == '\r' || r == '\n' {
			return -1
		}
		return r
	}, string(trimmed))
	if len(compact) < 16 {
		return nil, false
	}
	for _, encoding := range []*base64.Encoding{
		base64.StdEncoding, base64.RawStdEncoding,
		base64.URLEncoding, base64.RawURLEncoding,
	} {
		decoded, err := encoding.DecodeString(compact)
		if err != nil || len(decoded) == 0 {
			continue
		}
		if !utf8.Valid(decoded) {
			continue
		}
		return decoded, true
	}
	return nil, false
}

// buildConvertedConfig cleans converted proxies (drops empty
// values, fills/dedupes names) and emits the standard config.
// Zero usable nodes is the only conversion failure.
func buildConvertedConfig(proxies []map[string]any, skipped int) ([]byte, bool, error) {
	cleaned := make([]map[string]any, 0, len(proxies))
	usedNames := map[string]int{
		manualGroupName: 1,
		autoGroupName:   1,
		"DIRECT":        1,
		"REJECT":        1,
		"GLOBAL":        1,
	}
	for _, proxy := range proxies {
		proxyType, _ := proxy["type"].(string)
		if strings.TrimSpace(proxyType) == "" {
			skipped++
			continue
		}
		clean := cleanProxyMap(proxy)
		name, _ := clean["name"].(string)
		name = strings.TrimSpace(name)
		if name == "" {
			name = fmt.Sprintf("节点 %d", len(cleaned)+1)
		}
		if count, taken := usedNames[name]; taken {
			usedNames[name] = count + 1
			name = fmt.Sprintf("%s-%d", name, count+1)
			for {
				if _, taken := usedNames[name]; !taken {
					break
				}
				usedNames[name]++
				name = fmt.Sprintf("%s-%d", name, usedNames[name])
			}
		}
		usedNames[name] = 1
		clean["name"] = name
		cleaned = append(cleaned, clean)
	}

	if len(cleaned) == 0 {
		return nil, false, fmt.Errorf("这份订阅里没有可用的节点（%d 个节点无法识别），请确认链接没复制错，或在机场后台换用 Clash/mihomo 格式的链接", skipped)
	}
	if skipped > 0 {
		log.Infoln("subscription conversion skipped %d unconvertible node(s), kept %d", skipped, len(cleaned))
	}

	return emitConfigYAML(cleaned), true, nil
}

// cleanProxyMap drops nil/empty-string values (ConvertsV2Ray sets
// many optional fields to "") and normalizes a numeric string
// port to an int.
func cleanProxyMap(proxy map[string]any) map[string]any {
	clean := make(map[string]any, len(proxy))
	for key, value := range proxy {
		switch v := value.(type) {
		case nil:
			continue
		case string:
			if v == "" {
				continue
			}
			if key == "port" {
				if port, err := strconv.Atoi(v); err == nil {
					clean[key] = port
					continue
				}
			}
			clean[key] = v
		case map[string]any:
			if len(v) == 0 {
				continue
			}
			clean[key] = cleanProxyMap(v)
		case []any:
			if len(v) == 0 {
				continue
			}
			clean[key] = v
		default:
			clean[key] = value
		}
	}
	return clean
}

// emitConfigYAML writes the converted config as block-style YAML
// by hand: map key order is deterministic, long values are never
// line-wrapped, and `rules:` stays a block list so the Kotlin
// custom-rule splice and CN-direct injection keep working.
func emitConfigYAML(proxies []map[string]any) []byte {
	var b strings.Builder
	b.WriteString("# Converted by TuxunDL from a non-Clash subscription format.\n")
	b.WriteString("proxies:\n")
	for _, proxy := range proxies {
		writeYAMLMap(&b, proxy, 2, true)
	}

	names := make([]string, 0, len(proxies))
	for _, proxy := range proxies {
		name, _ := proxy["name"].(string)
		names = append(names, name)
	}

	b.WriteString("proxy-groups:\n")
	b.WriteString("  - name: " + yamlQuote(manualGroupName) + "\n")
	b.WriteString("    type: select\n")
	b.WriteString("    proxies:\n")
	b.WriteString("      - " + yamlQuote(autoGroupName) + "\n")
	for _, name := range names {
		b.WriteString("      - " + yamlQuote(name) + "\n")
	}
	b.WriteString("  - name: " + yamlQuote(autoGroupName) + "\n")
	b.WriteString("    type: url-test\n")
	b.WriteString("    url: \"http://www.gstatic.com/generate_204\"\n")
	b.WriteString("    interval: 300\n")
	b.WriteString("    tolerance: 50\n")
	b.WriteString("    proxies:\n")
	for _, name := range names {
		b.WriteString("      - " + yamlQuote(name) + "\n")
	}

	b.WriteString("rules:\n")
	b.WriteString("  - MATCH," + manualGroupName + "\n")
	return []byte(b.String())
}

// proxyKeyOrder puts the identifying keys first; the rest follow
// alphabetically.
var proxyKeyOrder = []string{"name", "type", "server", "port"}

func sortedProxyKeys(proxy map[string]any) []string {
	keys := make([]string, 0, len(proxy))
	seen := map[string]bool{}
	for _, key := range proxyKeyOrder {
		if _, ok := proxy[key]; ok {
			keys = append(keys, key)
			seen[key] = true
		}
	}
	rest := make([]string, 0, len(proxy))
	for key := range proxy {
		if !seen[key] {
			rest = append(rest, key)
		}
	}
	sort.Strings(rest)
	return append(keys, rest...)
}

// writeYAMLMap writes one mapping at the given indent. When
// listItem is set the first key rides on the "- " line.
func writeYAMLMap(b *strings.Builder, m map[string]any, indent int, listItem bool) {
	keys := sortedProxyKeys(m)
	pad := strings.Repeat(" ", indent)
	for i, key := range keys {
		prefix := pad
		if listItem && i == 0 {
			prefix = strings.Repeat(" ", indent-2) + "- "
		}
		writeYAMLValue(b, prefix, key, m[key], indent)
	}
}

func writeYAMLValue(b *strings.Builder, prefix, key string, value any, indent int) {
	switch v := value.(type) {
	case map[string]any:
		if len(v) == 0 {
			b.WriteString(prefix + key + ": {}\n")
			return
		}
		b.WriteString(prefix + key + ":\n")
		writeYAMLMap(b, v, indent+2, false)
	case []any:
		if len(v) == 0 {
			b.WriteString(prefix + key + ": []\n")
			return
		}
		b.WriteString(prefix + key + ":\n")
		for _, item := range v {
			writeYAMLListItem(b, item, indent+2)
		}
	case []string:
		if len(v) == 0 {
			b.WriteString(prefix + key + ": []\n")
			return
		}
		b.WriteString(prefix + key + ":\n")
		for _, item := range v {
			b.WriteString(strings.Repeat(" ", indent+2) + "- " + yamlQuote(item) + "\n")
		}
	default:
		b.WriteString(prefix + key + ": " + yamlScalar(value) + "\n")
	}
}

func writeYAMLListItem(b *strings.Builder, item any, indent int) {
	pad := strings.Repeat(" ", indent)
	switch v := item.(type) {
	case map[string]any:
		if len(v) == 0 {
			b.WriteString(pad + "- {}\n")
			return
		}
		writeYAMLMap(b, v, indent+2, true)
	case []any:
		b.WriteString(pad + "-\n")
		for _, sub := range v {
			writeYAMLListItem(b, sub, indent+2)
		}
	default:
		b.WriteString(pad + "- " + yamlScalar(item) + "\n")
	}
}

func yamlScalar(value any) string {
	switch v := value.(type) {
	case string:
		return yamlQuote(v)
	case bool:
		return strconv.FormatBool(v)
	case int:
		return strconv.Itoa(v)
	case int64:
		return strconv.FormatInt(v, 10)
	case uint64:
		return strconv.FormatUint(v, 10)
	case float64:
		return strconv.FormatFloat(v, 'g', -1, 64)
	case json.Number:
		return v.String()
	case nil:
		return "null"
	default:
		return yamlQuote(fmt.Sprint(v))
	}
}

// yamlQuote double-quotes a string with YAML escapes, keeping
// printable UTF-8 (node names with emoji/CJK) readable.
func yamlQuote(s string) string {
	var b strings.Builder
	b.WriteByte('"')
	for _, r := range s {
		switch r {
		case '"':
			b.WriteString("\\\"")
		case '\\':
			b.WriteString("\\\\")
		case '\n':
			b.WriteString("\\n")
		case '\r':
			b.WriteString("\\r")
		case '\t':
			b.WriteString("\\t")
		default:
			if r < 0x20 || r == 0x7f {
				fmt.Fprintf(&b, "\\u%04x", r)
			} else {
				b.WriteRune(r)
			}
		}
	}
	b.WriteByte('"')
	return b.String()
}

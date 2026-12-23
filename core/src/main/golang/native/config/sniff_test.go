package config

import (
	"encoding/base64"
	"strings"
	"testing"

	"github.com/metacubex/mihomo/common/yaml"
)

// Synthetic samples only — no real subscription links.

func vmessURI() string {
	payload := `{"v":"2","ps":"VMess 节点","add":"vmess.example.com","port":"443","id":"11111111-2222-3333-4444-555555555555","aid":"0","scy":"auto","net":"ws","type":"none","host":"cdn.example.com","path":"/ws","tls":"tls","sni":"vmess.example.com"}`
	return "vmess://" + base64.StdEncoding.EncodeToString([]byte(payload))
}

func sampleURIs() []string {
	ssUser := base64.URLEncoding.EncodeToString([]byte("aes-256-gcm:ss-password"))
	return []string{
		"ss://" + ssUser + "@ss.example.com:8388#SS%20%E8%8A%82%E7%82%B9",
		vmessURI(),
		"vless://11111111-2222-3333-4444-555555555555@vless.example.com:443?encryption=none&security=reality&sni=www.example.com&fp=chrome&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=abcd&type=tcp&flow=xtls-rprx-vision#VLESS%20Reality",
		"trojan://trojan-password@trojan.example.com:443?sni=trojan.example.com#Trojan%20%E8%8A%82%E7%82%B9",
		"hysteria2://hy2-password@hy2.example.com:443?sni=hy2.example.com&obfs=salamander&obfs-password=obfs-pass#HY2",
		"tuic://11111111-2222-3333-4444-555555555555:tuic-password@tuic.example.com:443?congestion_control=bbr&alpn=h3&sni=tuic.example.com#TUIC",
		"anytls://anytls-password@anytls.example.com:443?sni=anytls.example.com#AnyTLS",
		"socks5://user:pass@socks.example.com:1080#SOCKS5",
	}
}

// parseConverted asserts the output is a block-style config with
// the expected node count, both groups and the MATCH rule, and
// returns the parsed proxies.
func parseConverted(t *testing.T, out []byte, wantNodes int) []map[string]any {
	t.Helper()
	text := string(out)
	if !strings.Contains(text, "\nrules:\n  - MATCH,"+manualGroupName+"\n") {
		t.Fatalf("converted config lacks block-style MATCH rule:\n%s", text)
	}
	if strings.Contains(text, "rules: [") {
		t.Fatalf("rules must stay block style for splicing:\n%s", text)
	}
	var top map[string]any
	if err := yaml.Unmarshal(out, &top); err != nil {
		t.Fatalf("converted config does not parse as YAML: %v\n%s", err, text)
	}
	rawProxies, ok := top["proxies"].([]any)
	if !ok || len(rawProxies) != wantNodes {
		t.Fatalf("want %d proxies, got %v\n%s", wantNodes, top["proxies"], text)
	}
	proxies := make([]map[string]any, 0, len(rawProxies))
	names := map[string]bool{}
	for _, raw := range rawProxies {
		proxy, ok := raw.(map[string]any)
		if !ok {
			t.Fatalf("proxy is not a map: %v", raw)
		}
		name, _ := proxy["name"].(string)
		if name == "" || names[name] {
			t.Fatalf("proxy name empty or duplicated: %q", name)
		}
		names[name] = true
		if proxy["type"] == nil || proxy["type"] == "" {
			t.Fatalf("proxy %q has no type", name)
		}
		proxies = append(proxies, proxy)
	}
	groups, ok := top["proxy-groups"].([]any)
	if !ok || len(groups) != 2 {
		t.Fatalf("want 2 proxy-groups, got %v", top["proxy-groups"])
	}
	return proxies
}

func TestNormalizeBase64NodeString(t *testing.T) {
	body := base64.StdEncoding.EncodeToString([]byte(strings.Join(sampleURIs(), "\n")))
	out, changed, err := normalizeSubscription([]byte(body))
	if err != nil {
		t.Fatalf("base64 subscription failed: %v", err)
	}
	if !changed {
		t.Fatal("base64 subscription should be converted")
	}
	proxies := parseConverted(t, out, len(sampleURIs()))
	types := map[string]bool{}
	for _, proxy := range proxies {
		types[proxy["type"].(string)] = true
	}
	for _, want := range []string{"ss", "vmess", "vless", "trojan", "hysteria2", "tuic", "anytls", "socks5"} {
		if !types[want] {
			t.Errorf("missing converted type %s in %v", want, types)
		}
	}
}

func TestNormalizePlainURIList(t *testing.T) {
	out, changed, err := normalizeSubscription([]byte(strings.Join(sampleURIs(), "\n")))
	if err != nil {
		t.Fatalf("URI list failed: %v", err)
	}
	if !changed {
		t.Fatal("URI list should be converted")
	}
	parseConverted(t, out, len(sampleURIs()))
}

func TestNormalizeSingBoxJSON(t *testing.T) {
	body := `{
  "outbounds": [
    {"type": "selector", "tag": "select", "outbounds": ["ss1"]},
    {"type": "shadowsocks", "tag": "ss1", "server": "ss.example.com", "server_port": 8388, "method": "aes-256-gcm", "password": "pw", "plugin": "obfs-local", "plugin_opts": "obfs=http;obfs-host=cdn.example.com"},
    {"type": "vmess", "tag": "vmess1", "server": "vmess.example.com", "server_port": 443, "uuid": "11111111-2222-3333-4444-555555555555", "security": "auto", "tls": {"enabled": true, "server_name": "vmess.example.com"}, "transport": {"type": "ws", "path": "/ws", "headers": {"Host": "cdn.example.com"}}},
    {"type": "vless", "tag": "vless1", "server": "vless.example.com", "server_port": 443, "uuid": "11111111-2222-3333-4444-555555555555", "flow": "xtls-rprx-vision", "tls": {"enabled": true, "server_name": "www.example.com", "utls": {"enabled": true, "fingerprint": "chrome"}, "reality": {"enabled": true, "public_key": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "short_id": "abcd"}}},
    {"type": "trojan", "tag": "trojan1", "server": "trojan.example.com", "server_port": 443, "password": "pw", "tls": {"enabled": true, "server_name": "trojan.example.com", "insecure": true}},
    {"type": "hysteria2", "tag": "hy2", "server": "hy2.example.com", "server_port": 443, "password": "pw", "up_mbps": 50, "down_mbps": 100, "obfs": {"type": "salamander", "password": "obfs-pw"}, "tls": {"enabled": true, "server_name": "hy2.example.com"}},
    {"type": "tuic", "tag": "tuic1", "server": "tuic.example.com", "server_port": 443, "uuid": "11111111-2222-3333-4444-555555555555", "password": "pw", "congestion_control": "bbr", "tls": {"enabled": true, "server_name": "tuic.example.com", "alpn": ["h3"]}},
    {"type": "anytls", "tag": "anytls1", "server": "anytls.example.com", "server_port": 443, "password": "pw", "tls": {"enabled": true, "server_name": "anytls.example.com"}},
    {"type": "socks", "tag": "socks1", "server": "socks.example.com", "server_port": 1080, "username": "user", "password": "pass"},
    {"type": "http", "tag": "http1", "server": "http.example.com", "server_port": 8080, "username": "user", "password": "pass"},
    {"type": "wireguard", "tag": "wg1", "server": "wg.example.com", "server_port": 51820, "private_key": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", "peer_public_key": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=", "local_address": ["10.0.0.2/32", "fd00::2/128"], "mtu": 1280},
    {"type": "direct", "tag": "direct"}
  ]
}`
	out, changed, err := normalizeSubscription([]byte(body))
	if err != nil {
		t.Fatalf("sing-box subscription failed: %v", err)
	}
	if !changed {
		t.Fatal("sing-box subscription should be converted")
	}
	proxies := parseConverted(t, out, 10)
	byName := map[string]map[string]any{}
	for _, proxy := range proxies {
		byName[proxy["name"].(string)] = proxy
	}
	if byName["ss1"]["plugin"] != "obfs-local" {
		t.Errorf("ss plugin lost: %v", byName["ss1"])
	}
	if byName["vless1"]["reality-opts"] == nil {
		t.Errorf("vless reality-opts lost: %v", byName["vless1"])
	}
	if byName["trojan1"]["skip-cert-verify"] != true {
		t.Errorf("trojan skip-cert-verify lost: %v", byName["trojan1"])
	}
	if byName["wg1"]["ip"] != "10.0.0.2" || byName["wg1"]["ipv6"] != "fd00::2" {
		t.Errorf("wireguard addresses wrong: %v", byName["wg1"])
	}
}

func TestNormalizeSurge(t *testing.T) {
	body := `[General]
loglevel = notify

[Proxy]
SS 节点 = ss, ss.example.com, 8388, encrypt-method=aes-256-gcm, password=ss-password, obfs=http, obfs-host=cdn.example.com, udp-relay=true
VMess 节点 = vmess, vmess.example.com, 443, username=11111111-2222-3333-4444-555555555555, ws=true, ws-path=/ws, ws-headers=Host:cdn.example.com, tls=true, sni=vmess.example.com
Trojan 节点 = trojan, trojan.example.com, 443, password=trojan-password, sni=trojan.example.com, skip-cert-verify=true
HY2 = hysteria2, hy2.example.com, 443, password=hy2-password, sni=hy2.example.com
DIRECT = direct

[Proxy Group]
Proxy = select, SS 节点, VMess 节点
`
	out, changed, err := normalizeSubscription([]byte(body))
	if err != nil {
		t.Fatalf("Surge subscription failed: %v", err)
	}
	if !changed {
		t.Fatal("Surge subscription should be converted")
	}
	proxies := parseConverted(t, out, 4)
	if proxies[0]["name"] != "SS 节点" || proxies[0]["cipher"] != "aes-256-gcm" {
		t.Errorf("surge ss wrong: %v", proxies[0])
	}
	if proxies[1]["network"] != "ws" || proxies[1]["servername"] != "vmess.example.com" {
		t.Errorf("surge vmess wrong: %v", proxies[1])
	}
}

func TestNormalizeQuantumultX(t *testing.T) {
	body := `[server_local]
shadowsocks=ss.example.com:8388, method=aes-256-gcm, password=ss-password, obfs=http, obfs-host=cdn.example.com, tag=SS 节点
vmess=vmess.example.com:443, method=auto, password=11111111-2222-3333-4444-555555555555, obfs=wss, obfs-host=cdn.example.com, obfs-uri=/ws, tag=VMess 节点
trojan=trojan.example.com:443, password=trojan-password, obfs-host=trojan.example.com, tls-verification=false, tag=Trojan 节点
`
	out, changed, err := normalizeSubscription([]byte(body))
	if err != nil {
		t.Fatalf("Quantumult X subscription failed: %v", err)
	}
	if !changed {
		t.Fatal("Quantumult X subscription should be converted")
	}
	proxies := parseConverted(t, out, 3)
	if proxies[1]["network"] != "ws" || proxies[1]["tls"] != true {
		t.Errorf("quanx vmess wrong: %v", proxies[1])
	}
	if proxies[2]["sni"] != "trojan.example.com" || proxies[2]["skip-cert-verify"] != true {
		t.Errorf("quanx trojan wrong: %v", proxies[2])
	}
}

func TestNormalizeHTML(t *testing.T) {
	body := "<!DOCTYPE html>\n<html><head><title>登录</title></head><body>请先登录</body></html>"
	_, _, err := normalizeSubscription([]byte(body))
	if err == nil || !strings.Contains(err.Error(), "网页") {
		t.Fatalf("HTML body should fail with a human message, got %v", err)
	}
}

func TestNormalizeClashYAMLUntouched(t *testing.T) {
	full := "mixed-port: 7890\nproxies:\n  - name: 节点一\n    type: ss\n    server: ss.example.com\n    port: 8388\n    cipher: aes-256-gcm\n    password: pw\nproxy-groups:\n  - name: Proxy\n    type: select\n    proxies: [节点一]\nrules:\n  - MATCH,Proxy\n"
	out, changed, err := normalizeSubscription([]byte(full))
	if err != nil || changed || string(out) != full {
		t.Fatalf("full Clash YAML must pass through untouched: changed=%v err=%v", changed, err)
	}

	onlyProxies := "proxies:\n  - name: 节点一\n    type: ss\n    server: ss.example.com\n    port: 8388\n    cipher: aes-256-gcm\n    password: pw\n"
	out, changed, err = normalizeSubscription([]byte(onlyProxies))
	if err != nil || changed || string(out) != onlyProxies {
		t.Fatalf("proxies-only YAML must pass through untouched: changed=%v err=%v", changed, err)
	}

	onlyProviders := "proxy-providers:\n  airport:\n    type: http\n    url: https://example.com/sub?token=secret\n    path: ./providers/airport.yaml\nrules:\n  - MATCH,DIRECT\n"
	out, changed, err = normalizeSubscription([]byte(onlyProviders))
	if err != nil || changed || string(out) != onlyProviders {
		t.Fatalf("proxy-providers YAML must pass through untouched: changed=%v err=%v", changed, err)
	}
}

func TestNormalizeAgeUntouched(t *testing.T) {
	body := "-----BEGIN AGE ENCRYPTED FILE-----\nYWdlLWVuY3J5cHRpb24ub3JnL3YxCi0+IFgyNTUx\n-----END AGE ENCRYPTED FILE-----\n"
	out, changed, err := normalizeSubscription([]byte(body))
	if err != nil || changed || string(out) != body {
		t.Fatalf("age config must pass through untouched: changed=%v err=%v", changed, err)
	}
}

func TestNormalizeYAMLSyntaxError(t *testing.T) {
	body := "proxies:\n  - name: [broken\nrules:\n  - MATCH,DIRECT\n"
	_, _, err := normalizeSubscription([]byte(body))
	if err == nil || !strings.Contains(err.Error(), "格式有误") {
		t.Fatalf("broken YAML should fail with a human message, got %v", err)
	}
}

func TestNormalizeZeroNodes(t *testing.T) {
	body := `{"outbounds": [{"type": "direct", "tag": "direct"}, {"type": "block", "tag": "block"}]}`
	_, _, err := normalizeSubscription([]byte(body))
	if err == nil || !strings.Contains(err.Error(), "无法转换") {
		t.Fatalf("zero-node sing-box should fail with a human message, got %v", err)
	}
}

func TestHumanizeErrors(t *testing.T) {
	if msg := httpStatusError(403, false).Error(); !strings.Contains(msg, "HTTP 403") || !strings.Contains(msg, "过期") {
		t.Errorf("403 message wrong: %s", msg)
	}
	if msg := httpStatusError(404, true).Error(); !strings.Contains(msg, "经代理") || !strings.Contains(msg, "不存在") {
		t.Errorf("404 message wrong: %s", msg)
	}
	if msg := httpStatusError(502, false).Error(); !strings.Contains(msg, "服务器出错") {
		t.Errorf("502 message wrong: %s", msg)
	}
}

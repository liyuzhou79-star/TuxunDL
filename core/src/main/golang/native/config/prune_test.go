package config

import (
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	P "path"
	"strings"
	"testing"

	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
)

func mustRawConfig(t *testing.T, text string) *config.RawConfig {
	t.Helper()
	cfg, err := config.UnmarshalRawConfig([]byte(text))
	if err != nil {
		t.Fatalf("UnmarshalRawConfig: %v", err)
	}
	return cfg
}

func proxyNamesOf(cfg *config.RawConfig) []string {
	names := []string{}
	for _, proxy := range cfg.Proxy {
		if name, ok := proxy["name"].(string); ok {
			names = append(names, name)
		}
	}
	return names
}

const goodSS = `
  - name: good
    type: ss
    server: example.com
    port: 8388
    cipher: aes-128-gcm
    password: secret
`

// Mixed bad/good nodes, duplicate names, a group referencing the
// bad node and a missing one, rules referencing missing targets:
// everything bad is pruned, the rest parses end to end.
func TestPruneMixedBadAndGood(t *testing.T) {
	cfg := mustRawConfig(t, `
proxies:
`+goodSS+`
  - name: bad-cipher
    type: ss
    server: example.com
    port: 8388
    cipher: no-such-cipher
    password: secret
  - name: unknown-type
    type: future-protocol
    server: example.com
    port: 443
  - name: good
    type: ss
    server: example.org
    port: 8388
    cipher: aes-256-gcm
    password: secret2
  - type: ss
    server: example.com
    port: 8388
    cipher: aes-128-gcm
    password: secret
proxy-groups:
  - name: Main
    type: select
    proxies: [good, bad-cipher, missing-node]
rules:
  - DOMAIN-SUFFIX,example.com,Main
  - DOMAIN-SUFFIX,gone.example,missing-node
  - MATCH,Main
`)

	report := pruneConfig(cfg)

	if report.SkippedProxies != 3 {
		t.Fatalf("SkippedProxies = %d, want 3 (bad cipher, unknown type, no name)", report.SkippedProxies)
	}
	if report.RenamedProxies != 1 {
		t.Fatalf("RenamedProxies = %d, want 1", report.RenamedProxies)
	}
	names := proxyNamesOf(cfg)
	if len(names) != 2 || names[0] != "good" || names[1] != "good (2)" {
		t.Fatalf("proxy names = %v, want [good good (2)]", names)
	}
	// Group reference still points at the first "good".
	members, _ := stringList(cfg.ProxyGroup[0]["proxies"])
	if len(members) != 1 || members[0] != "good" {
		t.Fatalf("group members = %v, want [good]", members)
	}
	if report.PrunedGroupMembers != 2 {
		t.Fatalf("PrunedGroupMembers = %d, want 2", report.PrunedGroupMembers)
	}
	if report.PrunedRules != 1 || len(cfg.Rule) != 2 {
		t.Fatalf("PrunedRules = %d rules = %v, want 1 pruned, 2 kept", report.PrunedRules, cfg.Rule)
	}

	if _, err := config.ParseRawConfig(cfg); err != nil {
		t.Fatalf("ParseRawConfig after prune: %v", err)
	}
}

// A group whose members all get pruned falls back to REJECT and
// keeps its name, so rules referencing it survive.
func TestPruneEmptyGroupFallsBackToReject(t *testing.T) {
	cfg := mustRawConfig(t, `
proxies:
`+goodSS+`
proxy-groups:
  - name: Empty
    type: select
    proxies: [missing-node]
  - name: Main
    type: select
    proxies: [good]
rules:
  - MATCH,Empty
`)

	report := pruneConfig(cfg)

	if report.EmptyGroupFallbacks != 1 {
		t.Fatalf("EmptyGroupFallbacks = %d, want 1", report.EmptyGroupFallbacks)
	}
	members, _ := stringList(cfg.ProxyGroup[0]["proxies"])
	if len(members) != 1 || members[0] != "REJECT" {
		t.Fatalf("empty group members = %v, want [REJECT]", members)
	}
	if len(cfg.Rule) != 1 {
		t.Fatalf("rules = %v, want MATCH,Empty kept", cfg.Rule)
	}
	if _, err := config.ParseRawConfig(cfg); err != nil {
		t.Fatalf("ParseRawConfig after prune: %v", err)
	}
}

// Emoji and comma node names survive pruning and group references;
// unknown fields pass through untouched.
func TestPruneEmojiCommaNamesAndUnknownFields(t *testing.T) {
	cfg := mustRawConfig(t, `
proxies:
  - name: "🇭🇰 香港, 节点一"
    type: ss
    server: example.com
    port: 8388
    cipher: aes-128-gcm
    password: secret
    future-field:
      nested: true
proxy-groups:
  - name: Main
    type: select
    proxies: ["🇭🇰 香港, 节点一"]
rules:
  - MATCH,Main
`)

	report := pruneConfig(cfg)

	if report.SkippedProxies != 0 || len(cfg.Proxy) != 1 {
		t.Fatalf("emoji/comma node pruned: report=%+v proxies=%v", report, proxyNamesOf(cfg))
	}
	if _, ok := cfg.Proxy[0]["future-field"]; !ok {
		t.Fatalf("unknown field dropped: %v", cfg.Proxy[0])
	}
	if _, err := config.ParseRawConfig(cfg); err != nil {
		t.Fatalf("ParseRawConfig after prune: %v", err)
	}
}

// Reality, xhttp and hysteria2-obfs nodes must not be mistaken
// for bad nodes.
func TestPruneModernProtocolsKept(t *testing.T) {
	key, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatalf("GenerateKey: %v", err)
	}
	publicKey := base64.RawURLEncoding.EncodeToString(key.PublicKey().Bytes())

	cfg := mustRawConfig(t, `
proxies:
  - name: reality
    type: vless
    server: example.com
    port: 443
    uuid: 11111111-2222-3333-4444-555555555555
    network: tcp
    tls: true
    flow: xtls-rprx-vision
    servername: www.example.com
    client-fingerprint: chrome
    reality-opts:
      public-key: `+publicKey+`
      short-id: ab12
  - name: xhttp
    type: vless
    server: example.com
    port: 443
    uuid: 11111111-2222-3333-4444-555555555555
    network: xhttp
    tls: true
    servername: example.com
    xhttp-opts:
      path: /xhttp
      host: example.com
      mode: auto
  - name: hy2
    type: hysteria2
    server: example.com
    port: 443
    password: secret
    obfs: salamander
    obfs-password: obfs-secret
    sni: example.com
    skip-cert-verify: true
proxy-groups:
  - name: Main
    type: select
    proxies: [reality, xhttp, hy2]
rules:
  - MATCH,Main
`)

	report := pruneConfig(cfg)

	if report.SkippedProxies != 0 || len(cfg.Proxy) != 3 {
		t.Fatalf("modern protocol node pruned: report=%+v proxies=%v", report, proxyNamesOf(cfg))
	}
	if _, err := config.ParseRawConfig(cfg); err != nil {
		t.Fatalf("ParseRawConfig after prune: %v", err)
	}
}

// The injected CN direct block (119 suffix rules + 2 RULE-SET)
// is never pruned.
func TestPruneKeepsCnDirectBlock(t *testing.T) {
	cfg := mustRawConfig(t, `
proxies:
`+goodSS+`
proxy-groups:
  - name: Main
    type: select
    proxies: [good]
rules:
  - MATCH,Main
`)
	cfg.RuleProvider = map[string]map[string]any{
		"tuxundl-cn-domain": {"type": "inline", "behavior": "domain", "payload": []string{}},
		"tuxundl-cn-ip":     {"type": "inline", "behavior": "ipcidr", "payload": []string{}},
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

	report := pruneConfig(cfg)

	if report.PrunedRules != 0 {
		t.Fatalf("PrunedRules = %d, want 0 (CN block untouched)", report.PrunedRules)
	}
	if len(cfg.Rule) != len(cnDirectSuffixes)+3 {
		t.Fatalf("rules = %d, want %d", len(cfg.Rule), len(cnDirectSuffixes)+3)
	}
}

// All nodes bad and no provider: human-readable failure. No
// proxies at all keeps validConfig's (humanised) failure.
func TestPruneAllBadFailsHuman(t *testing.T) {
	cfg := mustRawConfig(t, `
proxies:
  - name: bad
    type: future-protocol
    server: example.com
    port: 443
rules:
  - MATCH,DIRECT
`)

	err := patchPruneBadProxies(cfg, t.TempDir())
	if err == nil || !strings.Contains(err.Error(), "没有可用的节点") {
		t.Fatalf("patchPruneBadProxies err = %v, want human all-bad error", err)
	}

	empty := mustRawConfig(t, "rules:\n  - MATCH,DIRECT\n")
	if err := validConfig(empty, ""); err == nil ||
		!strings.Contains(err.Error(), "没有节点") {
		t.Fatalf("validConfig err = %v, want human empty error", err)
	}
}

// Skip counts reach the sidecar file and LastPruneReport.
func TestPruneReportSidecar(t *testing.T) {
	dir := t.TempDir()
	cfg := mustRawConfig(t, `
proxies:
`+goodSS+`
  - name: bad
    type: future-protocol
    server: example.com
    port: 443
rules:
  - MATCH,good
`)

	if err := patchPruneBadProxies(cfg, dir); err != nil {
		t.Fatalf("patchPruneBadProxies: %v", err)
	}

	if got := LastPruneReport(); got.SkippedProxies != 1 ||
		!strings.Contains(got.Message, "已跳过 1 个无法识别的节点") {
		t.Fatalf("LastPruneReport = %+v", got)
	}

	data, err := os.ReadFile(P.Join(dir, "prune-report.json"))
	if err != nil {
		t.Fatalf("sidecar: %v", err)
	}
	var sidecar PruneReport
	if err := json.Unmarshal(data, &sidecar); err != nil {
		t.Fatalf("sidecar json: %v", err)
	}
	if sidecar.SkippedProxies != 1 || sidecar.Message == "" {
		t.Fatalf("sidecar = %+v", sidecar)
	}
}

// Provider file with a bad node: pruned in place, good node
// survives, whole config parses.
func TestPruneProviderFileYaml(t *testing.T) {
	dir := t.TempDir()
	providerPath := P.Join(dir, "provider.yaml")
	err := os.WriteFile(providerPath, []byte(`
proxies:
  - name: from-provider
    type: ss
    server: example.com
    port: 8388
    cipher: aes-128-gcm
    password: secret
  - name: bad
    type: future-protocol
    server: example.com
    port: 443
`), 0o600)
	if err != nil {
		t.Fatalf("WriteFile: %v", err)
	}

	cfg := mustRawConfig(t, `
proxy-providers:
  airport:
    type: file
    path: `+providerPath+`
proxy-groups:
  - name: Main
    type: select
    use: [airport]
rules:
  - MATCH,Main
`)

	report := pruneConfig(cfg)

	if report.ProviderSkippedProxies != 1 {
		t.Fatalf("ProviderSkippedProxies = %d, want 1", report.ProviderSkippedProxies)
	}
	rewritten, err := os.ReadFile(providerPath)
	if err != nil {
		t.Fatalf("ReadFile: %v", err)
	}
	if strings.Contains(string(rewritten), "future-protocol") ||
		!strings.Contains(string(rewritten), "from-provider") {
		t.Fatalf("provider file not pruned in place:\n%s", rewritten)
	}
	// mihomo only accepts provider paths under its home dir;
	// the app sets that to the profile area.
	C.SetHomeDir(dir)
	if _, err := config.ParseRawConfig(cfg); err != nil {
		t.Fatalf("ParseRawConfig after prune: %v", err)
	}
}

// Base64 provider content: converted, bad node pruned, rewritten
// as YAML so mihomo does not reconvert into the bad node.
func TestPruneProviderFileBase64(t *testing.T) {
	dir := t.TempDir()
	providerPath := P.Join(dir, "provider.txt")

	good := "ss://" + base64.StdEncoding.EncodeToString(
		[]byte("aes-128-gcm:secret")) + "@example.com:8388#good-node"
	bad := "ss://" + base64.StdEncoding.EncodeToString(
		[]byte("no-such-cipher:secret")) + "@example.com:8388#bad-node"
	content := base64.StdEncoding.EncodeToString([]byte(good + "\n" + bad + "\n"))
	if err := os.WriteFile(providerPath, []byte(content), 0o600); err != nil {
		t.Fatalf("WriteFile: %v", err)
	}

	cfg := mustRawConfig(t, `
proxy-providers:
  airport:
    type: file
    path: `+providerPath+`
proxy-groups:
  - name: Main
    type: select
    use: [airport]
rules:
  - MATCH,Main
`)

	report := pruneConfig(cfg)

	if report.ProviderSkippedProxies != 1 {
		t.Fatalf("ProviderSkippedProxies = %d, want 1", report.ProviderSkippedProxies)
	}
	rewritten, err := os.ReadFile(providerPath)
	if err != nil {
		t.Fatalf("ReadFile: %v", err)
	}
	if !strings.Contains(string(rewritten), "good-node") ||
		strings.Contains(string(rewritten), "bad-node") {
		t.Fatalf("base64 provider not rewritten pruned:\n%s", rewritten)
	}
	C.SetHomeDir(dir)
	if _, err := config.ParseRawConfig(cfg); err != nil {
		t.Fatalf("ParseRawConfig after prune: %v", err)
	}
}

// Inline provider payload and cyclic groups degrade instead of
// failing the whole config.
func TestPruneInlineProviderAndGroupCycle(t *testing.T) {
	cfg := mustRawConfig(t, `
proxies:
`+goodSS+`
proxy-providers:
  inline-airport:
    type: inline
    payload:
      - name: inline-good
        type: ss
        server: example.com
        port: 8388
        cipher: aes-128-gcm
        password: secret
      - name: inline-bad
        type: future-protocol
        server: example.com
        port: 443
proxy-groups:
  - name: A
    type: select
    proxies: [B, good]
  - name: B
    type: select
    proxies: [A]
  - name: Main
    type: select
    use: [inline-airport, missing-provider]
rules:
  - MATCH,A
`)

	report := pruneConfig(cfg)

	if report.ProviderSkippedProxies != 1 {
		t.Fatalf("ProviderSkippedProxies = %d, want 1", report.ProviderSkippedProxies)
	}
	if _, err := config.ParseRawConfig(cfg); err != nil {
		t.Fatalf("ParseRawConfig after prune: %v", err)
	}
}

// First import: the provider file does not exist when process()
// prunes, it is fetched afterwards. The fetched-file pass must
// skip its bad node before the first Parse, and the merged report
// must carry the message FetchAndValid forwards to the user.
func TestPruneFetchedProviderFirstImport(t *testing.T) {
	dir := t.TempDir()
	providerPath := P.Join(dir, "providers", "airport.yaml")

	cfg := mustRawConfig(t, `
proxy-providers:
  airport:
    type: http
    url: https://example.com/provider.yaml
    path: `+providerPath+`
proxy-groups:
  - name: Main
    type: select
    use: [airport]
rules:
  - MATCH,Main
`)

	// process() pass: no file yet, nothing pruned, no message.
	if err := patchPruneBadProxies(cfg, dir); err != nil {
		t.Fatalf("patchPruneBadProxies: %v", err)
	}
	if got := LastPruneReport(); got.Message != "" {
		t.Fatalf("report before fetch = %+v, want no message", got)
	}

	// The fetch lands a file carrying one good and one bad node.
	if err := os.MkdirAll(P.Dir(providerPath), 0o700); err != nil {
		t.Fatal(err)
	}
	err := os.WriteFile(providerPath, []byte(`
proxies:
  - name: from-provider
    type: ss
    server: example.com
    port: 8388
    cipher: aes-128-gcm
    password: test-password
  - name: bad
    type: future-protocol
    server: example.com
    port: 443
`), 0o600)
	if err != nil {
		t.Fatalf("WriteFile: %v", err)
	}

	report, err := pruneFetchedProviderFiles(cfg, dir)
	if err != nil {
		t.Fatalf("pruneFetchedProviderFiles: %v", err)
	}
	if report.ProviderSkippedProxies != 1 {
		t.Fatalf("ProviderSkippedProxies = %d, want 1", report.ProviderSkippedProxies)
	}
	if !strings.Contains(report.Message, "已跳过 1 个无法识别的节点") ||
		!strings.Contains(report.Message, "其余正常导入") {
		t.Fatalf("report.Message = %q, want the user-facing skip summary", report.Message)
	}
	rewritten, err := os.ReadFile(providerPath)
	if err != nil {
		t.Fatalf("ReadFile: %v", err)
	}
	if strings.Contains(string(rewritten), "future-protocol") ||
		!strings.Contains(string(rewritten), "from-provider") {
		t.Fatalf("fetched provider file not pruned in place:\n%s", rewritten)
	}
	C.SetHomeDir(dir)
	if _, err := config.ParseRawConfig(cfg); err != nil {
		t.Fatalf("ParseRawConfig after fetched prune: %v", err)
	}
}

// A fetched provider whose every node is bad is dropped and its
// group `use` stripped; the inline node keeps the import alive.
func TestPruneFetchedProviderAllBadKeepsRest(t *testing.T) {
	dir := t.TempDir()
	providerPath := P.Join(dir, "airport.yaml")
	err := os.WriteFile(providerPath, []byte(`
proxies:
  - name: bad
    type: future-protocol
    server: example.com
    port: 443
`), 0o600)
	if err != nil {
		t.Fatalf("WriteFile: %v", err)
	}

	cfg := mustRawConfig(t, `
proxies:
`+goodSS+`
proxy-providers:
  airport:
    type: http
    url: https://example.com/provider.yaml
    path: `+providerPath+`
proxy-groups:
  - name: Main
    type: select
    proxies: [good]
    use: [airport]
rules:
  - MATCH,Main
`)
	// Simulate the process() pass having run before the fetch
	// landed the file: start from a clean stored report.
	storePruneReport(PruneReport{}, dir)

	report, err := pruneFetchedProviderFiles(cfg, dir)
	if err != nil {
		t.Fatalf("pruneFetchedProviderFiles: %v", err)
	}
	if report.SkippedProviders != 1 || len(cfg.ProxyProvider) != 0 {
		t.Fatalf("SkippedProviders = %d providers = %v, want the all-bad provider dropped",
			report.SkippedProviders, cfg.ProxyProvider)
	}
	use, _ := stringList(cfg.ProxyGroup[0]["use"])
	if len(use) != 0 {
		t.Fatalf("group use = %v, want stripped of the dropped provider", use)
	}
	C.SetHomeDir(dir)
	if _, err := config.ParseRawConfig(cfg); err != nil {
		t.Fatalf("ParseRawConfig after dropping all-bad provider: %v", err)
	}
}

// The all-bad provider was the only node source: the fetched pass
// fails the import with the human reason instead of leaving an
// empty config for Parse to reject in English.
func TestPruneFetchedProviderAllBadOnlySourceFails(t *testing.T) {
	dir := t.TempDir()
	providerPath := P.Join(dir, "airport.yaml")
	err := os.WriteFile(providerPath, []byte(`
proxies:
  - name: bad
    type: future-protocol
    server: example.com
    port: 443
`), 0o600)
	if err != nil {
		t.Fatalf("WriteFile: %v", err)
	}

	cfg := mustRawConfig(t, `
proxy-providers:
  airport:
    type: http
    url: https://example.com/provider.yaml
    path: `+providerPath+`
proxy-groups:
  - name: Main
    type: select
    use: [airport]
rules:
  - MATCH,Main
`)
	storePruneReport(PruneReport{}, dir)

	if _, err := pruneFetchedProviderFiles(cfg, dir); err == nil ||
		!strings.Contains(err.Error(), "没有可用的节点") {
		t.Fatalf("pruneFetchedProviderFiles err = %v, want human all-bad error", err)
	}
}

// End to end over a local HTTP server: first import of a
// subscription whose provider file carries a bad node succeeds,
// and the skip summary is forwarded as a PruneReport status.
func TestFetchAndValidFirstImportPruneStatus(t *testing.T) {
	mux := http.NewServeMux()
	mux.HandleFunc("/provider.yaml", func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`
proxies:
  - name: from-provider
    type: ss
    server: example.com
    port: 8388
    cipher: aes-128-gcm
    password: test-password
  - name: bad
    type: future-protocol
    server: example.com
    port: 443
`))
	})
	server := httptest.NewServer(mux)
	defer server.Close()
	mux.HandleFunc("/sub.yaml", func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`
proxy-providers:
  airport:
    type: http
    url: ` + server.URL + `/provider.yaml
    path: ./providers/airport.yaml
proxy-groups:
  - name: Main
    type: select
    use: [airport]
rules:
  - MATCH,Main
`))
	})

	dir := t.TempDir()
	C.SetHomeDir(dir)
	var statuses []Status
	err := FetchAndValid(dir, server.URL+"/sub.yaml", true, 0, "", func(text string) {
		var status Status
		if err := json.Unmarshal([]byte(text), &status); err == nil {
			statuses = append(statuses, status)
		}
	})
	if err != nil {
		t.Fatalf("FetchAndValid first import: %v", err)
	}

	var pruneMessages []string
	for _, status := range statuses {
		if status.Action == "PruneReport" {
			pruneMessages = append(pruneMessages, status.Args...)
		}
	}
	if len(pruneMessages) != 1 ||
		!strings.Contains(pruneMessages[0], "已跳过 1 个无法识别的节点") {
		t.Fatalf("PruneReport statuses = %v, want one skip summary", pruneMessages)
	}
}

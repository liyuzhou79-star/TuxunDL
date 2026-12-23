package config

// Bad-node pruning (subscription import compat, 1.7.50 design card).
//
// mihomo's parseProxies/parseRules are all-or-nothing: the first
// semantically bad proxy, a duplicate name, a group member or rule
// target that does not exist, and the whole subscription fails to
// import, even though every other node is fine. Other clients skip
// the bad entries and import the rest; this processor does the same
// on the raw config, before ParseRawConfig ever sees it:
//
//   - every inline proxy is trial-parsed with adapter.ParseProxy
//     (the exact call parseProxies makes); failures and unknown
//     types are skipped and counted, never fatal by themselves;
//   - duplicate names are renamed with a " (2)" / " (3)" suffix.
//     References keep pointing at the first node of that name,
//     exactly as they did when the duplicate was fatal;
//   - group members / `use` entries that name nothing that survived
//     are removed; a group left with no members, no providers and
//     no include-all falls back to REJECT (not DIRECT: silently
//     sending traffic that was meant for a proxy out direct is a
//     leak, REJECT makes the breakage visible and keeps the group
//     name alive so rules referencing it do not cascade-die);
//   - rules whose target (or RULE-SET provider) does not exist are
//     removed and counted. The injected CN direct block targets
//     DIRECT and the two tuxundl-cn-* providers patchCnDirectProviders
//     just defined, so it is never pruned; an explicit guard below
//     keeps it that way even if those definitions change;
//   - proxy-provider files that already exist on disk get the same
//     treatment in place (YAML proxies trial-parsed one by one;
//     base64 / URI-list content goes through mihomo's ConvertsV2Ray
//     first and is rewritten as pruned YAML). A provider whose file
//     does not exist yet -- first import, fetched after process()
//     runs -- cannot be pruned here, so FetchAndValid runs
//     pruneFetchedProviderFiles after the provider fetch and
//     before Parse: a bad node in a freshly fetched provider file
//     is skipped on the first import too, not just on retry.
//     Provider fetch failures keep their existing
//     whole-update-fails semantics: an unparseable provider file
//     is left exactly as found.
//
// Placement: last before validConfig, after patchProviders, so the
// protection order is untouched (external-controller cleared before
// the override, tun forced off, tproxy/redir/tun listeners removed,
// provider paths already clamped into the profile dir -- the clamp
// is what makes rewriting provider files here safe) and the CN
// providers/rules already exist for the rule check. The one earlier
// processor that can leave a reference to a node pruned here is
// patchDnsAntiLeakPin; its "#proxy" fragment is stripped below when
// the pinned name was pruned, which degrades to the same unpinned
// behaviour that processor already accepts when no MATCH target
// exists.
//
// Skip counts must reach the user, not be swallowed. The report is
// published three ways: a warning log line, LastPruneReport() plus
// a prune-report.json sidecar in the profile dir, and -- the one
// the user actually sees -- FetchAndValid forwards Message as a
// "PruneReport" FetchStatus after a successful Parse, which the
// Kotlin side turns into a snackbar / update notification. That
// status is emitted only on the import/update validation path,
// never on Load, so an old report cannot re-pop on every start.

import (
	"encoding/json"
	"fmt"
	"os"
	P "path"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/dlclark/regexp2"

	"cfa/native/common"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/common/convert"
	"github.com/metacubex/mihomo/common/utils"
	"github.com/metacubex/mihomo/common/yaml"
	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/rules"
	RC "github.com/metacubex/mihomo/rules/common"
)

// PruneReport counts what patchPruneBadProxies removed or renamed
// during the most recent process() run. Message is the ready-made
// user-facing summary ("" when nothing was touched).
type PruneReport struct {
	SkippedProxies         int    `json:"skippedProxies"`
	RenamedProxies         int    `json:"renamedProxies"`
	SkippedGroups          int    `json:"skippedGroups"`
	PrunedGroupMembers     int    `json:"prunedGroupMembers"`
	EmptyGroupFallbacks    int    `json:"emptyGroupFallbacks"`
	PrunedRules            int    `json:"prunedRules"`
	SkippedProviders       int    `json:"skippedProviders"`
	ProviderSkippedProxies int    `json:"providerSkippedProxies"`
	Message                string `json:"message"`
	UpdatedAt              int64  `json:"updatedAt"`

	// hadProxies records whether the profile carried any inline
	// proxies before pruning, so the all-bad failure can say so.
	hadProxies bool
}

func (r *PruneReport) touched() bool {
	return r.SkippedProxies+r.RenamedProxies+r.SkippedGroups+
		r.PrunedGroupMembers+r.EmptyGroupFallbacks+r.PrunedRules+
		r.SkippedProviders+r.ProviderSkippedProxies > 0
}

func (r *PruneReport) buildMessage() string {
	if !r.touched() {
		return ""
	}

	var parts []string
	if n := r.SkippedProxies + r.ProviderSkippedProxies; n > 0 {
		parts = append(parts, fmt.Sprintf("已跳过 %d 个无法识别的节点", n))
	}
	if r.RenamedProxies > 0 {
		parts = append(parts, fmt.Sprintf("%d 个重名节点已自动改名", r.RenamedProxies))
	}
	if r.SkippedGroups > 0 {
		parts = append(parts, fmt.Sprintf("已跳过 %d 个无法识别的节点组", r.SkippedGroups))
	}
	if r.PrunedRules > 0 {
		parts = append(parts, fmt.Sprintf("已移除 %d 条指向不存在节点的规则", r.PrunedRules))
	}
	if r.SkippedProviders > 0 {
		parts = append(parts, fmt.Sprintf("已跳过 %d 个无法识别的节点来源", r.SkippedProviders))
	}
	if len(parts) == 0 {
		parts = append(parts, "已自动修复订阅里的无效引用")
	}

	return strings.Join(parts, "，") + "，其余正常导入"
}

var (
	lastPruneMu     sync.Mutex
	lastPruneReport PruneReport
)

// LastPruneReport returns the prune counts from the most recent
// process() / fetched-provider pruning run. FetchAndValid
// forwards its Message to the UI as a PruneReport FetchStatus.
func LastPruneReport() PruneReport {
	lastPruneMu.Lock()
	defer lastPruneMu.Unlock()

	return lastPruneReport
}

func storePruneReport(report PruneReport, profileDir string) PruneReport {
	report.Message = report.buildMessage()
	report.UpdatedAt = time.Now().UnixMilli()

	lastPruneMu.Lock()
	lastPruneReport = report
	lastPruneMu.Unlock()

	if report.Message != "" {
		log.Warnln("subscription prune: %s", report.Message)
	}

	// Sidecar for the UI; written even when all counts are zero so
	// a stale report from a previous subscription version never
	// outlives the config it described. Best-effort: a profile dir
	// that cannot be written must not fail the load.
	if profileDir != "" {
		if data, err := json.Marshal(report); err == nil {
			_ = os.WriteFile(P.Join(profileDir, "prune-report.json"), data, 0o600)
		}
	}

	// Returned with Message/UpdatedAt filled in: the caller's copy
	// predates buildMessage, and FetchAndValid forwards Message.
	return report
}

// builtinProxyNames mirrors the proxies parseProxies seeds before
// any user proxy, plus GLOBAL: a user proxy called GLOBAL would be
// silently overwritten by the auto-created GLOBAL selector, so it
// counts as taken for proxies (a user *group* called GLOBAL is the
// supported way to define it and is allowed through below).
var builtinProxyNames = map[string]bool{
	"DIRECT": true, "REJECT": true, "REJECT-DROP": true,
	"COMPATIBLE": true, "PASS": true, "PASS-RULE": true,
	"GLOBAL": true,
}

func patchPruneBadProxies(cfg *config.RawConfig, profileDir string) error {
	report := pruneConfig(cfg)
	storePruneReport(report, profileDir)

	// Everything pruned away and nothing else to fall back on:
	// fail here with the reason, instead of validConfig's generic
	// "no proxies" or a mihomo parse error. A profile that never
	// had proxies or providers keeps validConfig's semantics.
	if len(cfg.Proxy) == 0 && len(cfg.ProxyProvider) == 0 && report.hadProxies {
		return fmt.Errorf("订阅里的 %d 个节点都无法识别，没有可用的节点，请确认链接完整，或到机场后台重新复制订阅链接再试",
			report.SkippedProxies)
	}

	return nil
}

// pruneFetchedProviderFiles is the second pruning pass, run by
// FetchAndValid after provider files have been fetched and before
// Parse. process() already pruned every provider file that existed
// at UnmarshalAndPatch time; this pass covers the ones that only
// came into existence during the fetch (first import, or a bad
// file deleted and refetched), which used to reach Parse unpruned
// and fail the whole first import over one bad node. Re-pruning an
// already-pruned file is a no-op (nothing left to skip, file not
// rewritten), so existing files need no special casing. Counts
// accumulate onto the process() report and the merged report is
// stored again, so the sidecar and the FetchStatus message the
// user sees include the fetched-file skips.
//
// A fetched provider whose every node is bad is removed from the
// config (its file is left as found, exactly like the process()
// pass) and group `use` references to it are stripped, with the
// same REJECT fallback for a group left empty -- groups were
// already pruned before the fetch, so this pass must not leave a
// dangling `use` behind for Parse to die on. If that removal
// leaves no proxies and no providers at all, the import fails
// here with the human all-bad reason instead of a mihomo error.
// Files that are not YAML-with-proxies or a convertible node
// string are untouched: provider parse failure keeps its
// whole-update semantics in Parse.
func pruneFetchedProviderFiles(cfg *config.RawConfig, profileDir string) (PruneReport, error) {
	report := LastPruneReport()
	removedNames := map[string]bool{}
	removedProviders := map[string]bool{}

	for name, provider := range cfg.ProxyProvider {
		providerType, _ := provider["type"].(string)
		if providerType != "file" && providerType != "http" {
			continue
		}
		path, _ := provider["path"].(string)
		if path == "" {
			continue
		}
		// path was clamped into the profile dir by
		// patchProviders, same as the process() pass.
		if hadProxies, allBad := pruneProviderFile(path, &report, removedNames); hadProxies && allBad {
			delete(cfg.ProxyProvider, name)
			removedProviders[name] = true
			report.SkippedProviders++
			log.Warnln("subscription prune: removed fetched provider %s whose file has no usable proxy", name)
		}
	}

	if len(removedProviders) > 0 {
		for _, group := range cfg.ProxyGroup {
			use, ok := stringList(group["use"])
			if !ok {
				continue
			}
			surviving := make([]string, 0, len(use))
			for _, providerName := range use {
				if removedProviders[providerName] {
					report.PrunedGroupMembers++
				} else {
					surviving = append(surviving, providerName)
				}
			}
			group["use"] = surviving

			members, _ := stringList(group["proxies"])
			if len(members) == 0 && len(surviving) == 0 && !groupIncludeAll(group) {
				group["proxies"] = []string{"REJECT"}
				report.EmptyGroupFallbacks++
				log.Warnln("subscription prune: group %s left empty, falling back to REJECT", group["name"])
			}
		}
	}

	report = storePruneReport(report, profileDir)

	if len(cfg.Proxy) == 0 && len(cfg.ProxyProvider) == 0 &&
		(report.hadProxies || len(removedProviders) > 0) {
		return report, fmt.Errorf("订阅里的节点都无法识别，没有可用的节点，请确认链接完整，或到机场后台重新复制订阅链接再试")
	}

	return report, nil
}

func pruneConfig(cfg *config.RawConfig) PruneReport {
	report := PruneReport{hadProxies: len(cfg.Proxy) > 0}
	removedNames := map[string]bool{}

	// Inline proxies.
	taken := map[string]bool{}
	for name := range builtinProxyNames {
		taken[name] = true
	}
	cfg.Proxy = pruneProxyList(cfg.Proxy, taken, &report, false, removedNames)
	proxyNames := map[string]bool{}
	for _, proxy := range cfg.Proxy {
		if name, ok := proxy["name"].(string); ok {
			proxyNames[name] = true
		}
	}

	// Providers (inline payloads and files already on disk) before
	// groups, so group `use` pruning sees the surviving set.
	pruneProviders(cfg, &report, removedNames)

	// Groups.
	groupNames := pruneGroups(cfg, proxyNames, &report, removedNames)

	allNames := map[string]bool{}
	for name := range builtinProxyNames {
		allNames[name] = true
	}
	for name := range proxyNames {
		allNames[name] = true
	}
	for name := range groupNames {
		allNames[name] = true
	}

	// dialer-proxy references to pruned/unknown names, and cycles,
	// are whole-config failures in validateDialerProxies; dropping
	// the key keeps the node (it just dials directly).
	pruneDialerProxies(cfg, allNames)

	// Rules (top level and sub-rules).
	cfg.Rule = pruneRules(cfg.Rule, cfg, allNames, &report)
	for name, subRules := range cfg.SubRules {
		cfg.SubRules[name] = pruneRules(subRules, cfg, allNames, &report)
	}

	// References left dangling by pruning in places earlier
	// processors wrote: DNS anti-leak pins, provider fetch proxy,
	// listener proxy. Only names actually removed are touched.
	stripRemovedReferences(cfg, removedNames)

	return report
}

// pruneProxyList trial-parses each mapping with adapter.ParseProxy
// and returns the survivors. taken holds names already claimed
// (builtins, earlier survivors); duplicates are renamed in place.
// Unknown fields are left untouched -- ParseProxy ignores them and
// they pass through to the real parse unchanged.
func pruneProxyList(list []map[string]any, taken map[string]bool, report *PruneReport, fromProvider bool, removedNames map[string]bool) []map[string]any {
	kept := make([]map[string]any, 0, len(list))

	for _, mapping := range list {
		name, _ := mapping["name"].(string)
		if strings.TrimSpace(name) == "" {
			countSkippedProxy(report, fromProvider)
			log.Warnln("subscription prune: skipped a proxy with no name")
			continue
		}

		if err := trialParseProxy(mapping); err != nil {
			countSkippedProxy(report, fromProvider)
			removedNames[name] = true
			log.Warnln("subscription prune: skipped proxy %s: %s",
				name, common.ScrubURLs(err.Error()))
			continue
		}

		if taken[name] {
			renamed := uniqueProxyName(name, taken)
			mapping["name"] = renamed
			report.RenamedProxies++
			log.Warnln("subscription prune: duplicate proxy name %s renamed to %s", name, renamed)
			name = renamed
		}
		taken[name] = true
		kept = append(kept, mapping)
	}

	return kept
}

func countSkippedProxy(report *PruneReport, fromProvider bool) {
	if fromProvider {
		report.ProviderSkippedProxies++
	} else {
		report.SkippedProxies++
	}
}

func uniqueProxyName(name string, taken map[string]bool) string {
	for i := 2; ; i++ {
		candidate := name + " (" + strconv.Itoa(i) + ")"
		if !taken[candidate] {
			return candidate
		}
	}
}

// trialParseProxy is adapter.ParseProxy with a panic guard: a
// hostile or malformed mapping must cost one node, not the process.
func trialParseProxy(mapping map[string]any) (err error) {
	defer func() {
		if recovered := recover(); recovered != nil {
			err = fmt.Errorf("parse panic: %v", recovered)
		}
	}()

	_, err = adapter.ParseProxy(mapping)
	return err
}

// pruneProviders handles inline payloads and on-disk provider
// files. Providers that cannot be parsed by mihomo at all (unknown
// type, the reserved name, an inline payload with nothing usable,
// a file whose every node is bad) are removed from the config so
// groups referencing them degrade instead of the whole import
// dying; their files are left alone except for the in-place node
// pruning in pruneProviderFile.
func pruneProviders(cfg *config.RawConfig, report *PruneReport, removedNames map[string]bool) {
	for name, provider := range cfg.ProxyProvider {
		providerType, _ := provider["type"].(string)

		switch {
		case name == "default": // provider.ReservedName
			delete(cfg.ProxyProvider, name)
			report.SkippedProviders++
			log.Warnln("subscription prune: removed proxy provider with reserved name %s", name)
		case providerType == "inline":
			payload := proxyMappings(provider["payload"])
			taken := map[string]bool{}
			for builtin := range builtinProxyNames {
				taken[builtin] = true
			}
			kept := pruneProxyList(payload, taken, report, true, removedNames)
			if len(kept) == 0 {
				delete(cfg.ProxyProvider, name)
				report.SkippedProviders++
				log.Warnln("subscription prune: removed inline provider %s with no usable proxy", name)
			} else {
				provider["payload"] = kept
			}
		case providerType == "file" || providerType == "http":
			// A payload on a file/http provider is mihomo's
			// fallback node list, parsed eagerly at provider
			// creation; prune it like an inline payload.
			if _, hasPayload := provider["payload"]; hasPayload {
				taken := map[string]bool{}
				for builtin := range builtinProxyNames {
					taken[builtin] = true
				}
				kept := pruneProxyList(proxyMappings(provider["payload"]), taken, report, true, removedNames)
				if len(kept) == 0 {
					delete(provider, "payload")
				} else {
					provider["payload"] = kept
				}
			}

			path, _ := provider["path"].(string)
			if path == "" {
				continue
			}
			// path was clamped into the profile dir by
			// patchProviders; only an existing file can be
			// pruned (see header for the first-import gap).
			if hadProxies, allBad := pruneProviderFile(path, report, removedNames); hadProxies && allBad {
				delete(cfg.ProxyProvider, name)
				report.SkippedProviders++
				log.Warnln("subscription prune: removed provider %s whose file has no usable proxy", name)
			}
		default:
			delete(cfg.ProxyProvider, name)
			report.SkippedProviders++
			log.Warnln("subscription prune: removed proxy provider %s with unknown type %q", name, providerType)
		}
	}
}

// proxyMappings normalises a YAML/JSON-decoded payload value
// ([]any of map[string]any, or already []map[string]any from an
// earlier pass) into proxy mappings. Non-mapping entries are
// dropped by the caller-visible count only through trial parsing
// of an empty mapping, so they are kept as empty maps here.
func proxyMappings(value any) []map[string]any {
	switch list := value.(type) {
	case []map[string]any:
		return list
	case []any:
		mappings := make([]map[string]any, 0, len(list))
		for _, entry := range list {
			if mapping, ok := entry.(map[string]any); ok {
				mappings = append(mappings, mapping)
			} else {
				mappings = append(mappings, map[string]any{})
			}
		}
		return mappings
	default:
		return nil
	}
}

// maxProviderPruneBytes mirrors fetch.go's provider cap: a bigger
// file is not read whole here (mihomo will judge it as before).
const maxProviderPruneBytes = 64 << 20

// pruneProviderFile prunes one existing provider file in place.
// hadProxies reports whether the file carried a proxy list at all;
// allBad whether pruning left it empty. Files that are neither
// YAML-with-proxies nor convertible base64/URI lists (HTML error
// pages, age-encrypted content, corrupt YAML) are left untouched:
// provider fetch/parse failure keeps its whole-update semantics.
func pruneProviderFile(path string, report *PruneReport, removedNames map[string]bool) (hadProxies bool, allBad bool) {
	info, err := os.Stat(path)
	if err != nil || info.Size() == 0 || info.Size() > maxProviderPruneBytes {
		return false, false
	}

	data, err := os.ReadFile(path)
	if err != nil {
		return false, false
	}

	var document map[string]any
	var proxies []map[string]any
	converted := false
	if err := yaml.Unmarshal(data, &document); err == nil {
		if raw, ok := document["proxies"]; ok {
			proxies = proxyMappings(raw)
			hadProxies = true
		}
	}
	if !hadProxies {
		// base64 node string or plain URI list: the same
		// conversion mihomo's provider parser falls back to.
		convertedProxies, err := convert.ConvertsV2Ray(data)
		if err != nil || len(convertedProxies) == 0 {
			return false, false
		}
		proxies = convertedProxies
		document = map[string]any{}
		converted = true
		hadProxies = true
	}

	before := *report
	taken := map[string]bool{}
	for builtin := range builtinProxyNames {
		taken[builtin] = true
	}
	kept := pruneProxyList(proxies, taken, report, true, removedNames)
	if len(kept) == 0 {
		return true, true
	}

	// Rewrite only when something actually changed (or the file
	// was a converted node string, which must become YAML or
	// mihomo would reconvert and meet the bad nodes again).
	// Other top-level keys of a YAML provider file are preserved.
	if !converted && report.ProviderSkippedProxies == before.ProviderSkippedProxies &&
		report.RenamedProxies == before.RenamedProxies {
		return true, false
	}

	document["proxies"] = kept
	out, err := yaml.Marshal(document)
	if err != nil {
		log.Warnln("subscription prune: provider file %s rewrite marshal: %s", path, err)
		return true, false
	}

	temp := path + ".prune-tmp"
	if err := os.WriteFile(temp, out, 0o600); err != nil {
		log.Warnln("subscription prune: provider file %s rewrite: %s", path, err)
		return true, false
	}
	if err := os.Rename(temp, path); err != nil {
		_ = os.Remove(temp)
		log.Warnln("subscription prune: provider file %s rename: %s", path, err)
	}

	return true, false
}

var validGroupTypes = map[string]bool{
	"select": true, "url-test": true,
	"fallback": true, "load-balance": true,
}

// pruneGroups validates group definitions, renames duplicates,
// removes members/use entries that name nothing surviving, breaks
// reference cycles, and gives emptied groups the REJECT fallback
// described in the header. Returns the surviving group names.
func pruneGroups(cfg *config.RawConfig, proxyNames map[string]bool, report *PruneReport, removedNames map[string]bool) map[string]bool {
	taken := map[string]bool{}
	for name := range builtinProxyNames {
		if name != "GLOBAL" { // a user GLOBAL group is supported
			taken[name] = true
		}
	}
	for name := range proxyNames {
		taken[name] = true
	}

	kept := make([]map[string]any, 0, len(cfg.ProxyGroup))
	groupNames := map[string]bool{}

	for _, group := range cfg.ProxyGroup {
		name, _ := group["name"].(string)
		groupType, _ := group["type"].(string)
		if strings.TrimSpace(name) == "" || !validGroupTypes[groupType] {
			report.SkippedGroups++
			if name != "" {
				removedNames[name] = true
			}
			log.Warnln("subscription prune: skipped proxy group %q with type %q", name, groupType)
			continue
		}

		if taken[name] {
			renamed := uniqueProxyName(name, taken)
			group["name"] = renamed
			report.RenamedProxies++
			log.Warnln("subscription prune: duplicate group name %s renamed to %s", name, renamed)
			name = renamed
		}
		taken[name] = true
		groupNames[name] = true
		kept = append(kept, group)
	}
	cfg.ProxyGroup = kept

	memberNames := map[string]bool{}
	for name := range builtinProxyNames {
		// GLOBAL only exists at group-parse time when the user
		// defined it as a group; the auto-created selector is
		// added after all groups are parsed, so a member
		// reference to it would fail the whole config.
		if name != "GLOBAL" {
			memberNames[name] = true
		}
	}
	for name := range proxyNames {
		memberNames[name] = true
	}
	for name := range groupNames {
		memberNames[name] = true
	}

	for _, group := range cfg.ProxyGroup {
		if members, ok := stringList(group["proxies"]); ok {
			surviving := make([]string, 0, len(members))
			for _, member := range members {
				if memberNames[member] {
					surviving = append(surviving, member)
				} else {
					report.PrunedGroupMembers++
				}
			}
			group["proxies"] = surviving
		} else if _, present := group["proxies"]; present {
			// A proxies value that is not a list fails the
			// group decode wholesale; drop the key.
			delete(group, "proxies")
			report.PrunedGroupMembers++
		}

		if use, ok := stringList(group["use"]); ok {
			surviving := make([]string, 0, len(use))
			for _, providerName := range use {
				if _, exists := cfg.ProxyProvider[providerName]; exists {
					surviving = append(surviving, providerName)
				} else {
					report.PrunedGroupMembers++
				}
			}
			group["use"] = surviving
		} else if _, present := group["use"]; present {
			delete(group, "use")
			report.PrunedGroupMembers++
		}

		// empty-fallback must name a surviving non-group proxy;
		// anything else fails ParseProxyGroup. Dropping the key
		// restores mihomo's COMPATIBLE default.
		if fallback, ok := group["empty-fallback"].(string); ok && fallback != "" {
			if !proxyNames[fallback] && !builtinProxyNames[fallback] {
				delete(group, "empty-fallback")
			}
		}

		// An uncompilable filter panics (include-all-proxies) or
		// fails provider creation; drop just the filter.
		for _, key := range []string{"filter", "exclude-filter"} {
			if filter, ok := group[key].(string); ok && filter != "" && !validFilter(filter) {
				delete(group, key)
				log.Warnln("subscription prune: dropped invalid %s of group %s", key, group["name"])
			}
		}
		if status, ok := group["expected-status"].(string); ok && status != "" {
			if _, err := utils.NewUnsignedRanges[uint16](status); err != nil {
				delete(group, "expected-status")
			}
		}
	}

	breakGroupCycles(cfg, groupNames, report)

	for _, group := range cfg.ProxyGroup {
		members, _ := stringList(group["proxies"])
		use, _ := stringList(group["use"])
		if len(members) == 0 && len(use) == 0 && !groupIncludeAll(group) {
			group["proxies"] = []string{"REJECT"}
			report.EmptyGroupFallbacks++
			log.Warnln("subscription prune: group %s left empty, falling back to REJECT", group["name"])
		}
	}

	return groupNames
}

func validFilter(filter string) bool {
	for _, part := range strings.Split(filter, "`") {
		if _, err := regexp2.Compile(part, regexp2.None); err != nil {
			return false
		}
	}
	return true
}

func groupIncludeAll(group map[string]any) bool {
	for _, key := range []string{"include-all", "include-all-proxies", "include-all-providers"} {
		switch value := group[key].(type) {
		case bool:
			if value {
				return true
			}
		case string:
			if parsed, err := strconv.ParseBool(value); err == nil && parsed {
				return true
			}
		}
	}
	return false
}

// breakGroupCycles removes group->group member edges that close a
// reference loop (proxyGroupsDagSort rejects the whole config on
// any loop). Each removal strictly reduces the edge count, so the
// loop terminates.
func breakGroupCycles(cfg *config.RawConfig, groupNames map[string]bool, report *PruneReport) {
	groupsByName := map[string]map[string]any{}
	for _, group := range cfg.ProxyGroup {
		if name, ok := group["name"].(string); ok {
			groupsByName[name] = group
		}
	}

	for {
		removed := false
		const (
			visiting = 1
			done     = 2
		)
		state := map[string]int{}

		var visit func(name string) bool // returns true when an edge was removed
		visit = func(name string) bool {
			state[name] = visiting
			group := groupsByName[name]
			members, _ := stringList(group["proxies"])
			for i, member := range members {
				if !groupNames[member] {
					continue
				}
				if state[member] == visiting {
					group["proxies"] = append(members[:i:i], members[i+1:]...)
					report.PrunedGroupMembers++
					log.Warnln("subscription prune: removed cyclic group reference %s -> %s", name, member)
					return true
				}
				if state[member] == 0 && visit(member) {
					return true
				}
			}
			state[name] = done
			return false
		}

		for name := range groupsByName {
			if state[name] == 0 && visit(name) {
				removed = true
				break
			}
		}
		if !removed {
			return
		}
	}
}

func pruneDialerProxies(cfg *config.RawConfig, allNames map[string]bool) {
	dialerOf := map[string]string{}
	proxyByName := map[string]map[string]any{}

	for _, proxy := range cfg.Proxy {
		name, _ := proxy["name"].(string)
		proxyByName[name] = proxy
		dialer, _ := proxy["dialer-proxy"].(string)
		if dialer == "" {
			continue
		}
		if !allNames[dialer] {
			delete(proxy, "dialer-proxy")
			log.Warnln("subscription prune: proxy %s dialer-proxy %s not found, dropped", name, dialer)
			continue
		}
		dialerOf[name] = dialer
	}

	// Break dialer cycles the same way validateDialerProxies
	// detects them: walk each chain, drop the key that closes it.
	const (
		onPath  = 1
		acyclic = 2
	)
	state := map[string]int{}
	for name := range dialerOf {
		var path []string
		current := name
		for {
			next, ok := dialerOf[current]
			if !ok || state[current] == acyclic {
				break
			}
			if state[current] == onPath {
				delete(proxyByName[current], "dialer-proxy")
				delete(dialerOf, current)
				log.Warnln("subscription prune: proxy %s circular dialer-proxy dropped", current)
				break
			}
			state[current] = onPath
			path = append(path, current)
			current = next
		}
		for _, visited := range path {
			state[visited] = acyclic
		}
	}
}

// knownRuleTypes mirrors rules.ParseRule's switch. A rule of any
// other type fails the whole config parse.
var knownRuleTypes = map[string]bool{
	"DOMAIN": true, "DOMAIN-SUFFIX": true, "DOMAIN-KEYWORD": true,
	"DOMAIN-REGEX": true, "DOMAIN-WILDCARD": true,
	"GEOSITE": true, "GEOIP": true, "SRC-GEOIP": true,
	"IP-ASN": true, "SRC-IP-ASN": true,
	"IP-CIDR": true, "IP-CIDR6": true, "SRC-IP-CIDR": true,
	"IP-SUFFIX": true, "SRC-IP-SUFFIX": true,
	"SRC-PORT": true, "DST-PORT": true, "IN-PORT": true,
	"DSCP":         true,
	"PROCESS-NAME": true, "PROCESS-PATH": true,
	"PROCESS-NAME-REGEX": true, "PROCESS-PATH-REGEX": true,
	"PROCESS-NAME-WILDCARD": true, "PROCESS-PATH-WILDCARD": true,
	"NETWORK": true, "UID": true,
	"IN-TYPE": true, "IN-USER": true, "IN-NAME": true,
	"REMATCH-NAME": true,
	"SUB-RULE":     true, "AND": true, "OR": true, "NOT": true,
	"RULE-SET": true, "MATCH": true,
}

// ruleTypesNotTrialParsed are kept on target existence alone:
// logic rules need the parsed sub-rule map, and GEO* constructors
// initialise geodata as a side effect (a trial here could prune a
// valid rule just because the geo files are not ready yet).
var ruleTypesNotTrialParsed = map[string]bool{
	"SUB-RULE": true, "AND": true, "OR": true, "NOT": true,
	"GEOSITE": true, "GEOIP": true, "SRC-GEOIP": true,
	"IP-ASN": true, "SRC-IP-ASN": true, "RULE-SET": true,
}

func pruneRules(list []string, cfg *config.RawConfig, allNames map[string]bool, report *PruneReport) []string {
	kept := make([]string, 0, len(list))

	for _, line := range list {
		if keepRule(line, cfg, allNames) {
			kept = append(kept, line)
		} else {
			report.PrunedRules++
			log.Warnln("subscription prune: removed rule %s", line)
		}
	}

	return kept
}

func keepRule(line string, cfg *config.RawConfig, allNames map[string]bool) bool {
	trimmed := strings.TrimSpace(line)
	if trimmed == "" {
		return false
	}

	tp, payload, target, params := RC.ParseRulePayload(trimmed, true)

	// The injected CN direct block (119 DOMAIN-SUFFIX + 2
	// RULE-SET, all to DIRECT) must survive untouched.
	if target == "DIRECT" && payload != "" &&
		(tp == "DOMAIN-SUFFIX" ||
			(tp == "RULE-SET" && strings.HasPrefix(payload, "tuxundl-cn-"))) {
		return true
	}

	if !knownRuleTypes[tp] || target == "" {
		return false
	}
	if tp != "MATCH" && payload == "" {
		return false
	}

	if tp == "SUB-RULE" {
		if _, ok := cfg.SubRules[target]; !ok {
			return false
		}
	} else if !allNames[target] {
		// A target containing a comma cannot be represented in
		// rule syntax at all (mihomo splits on commas the same
		// way), so such a rule is removed rather than kept to
		// fail the whole parse; the node itself stays usable
		// through its group.
		return false
	}

	if tp == "RULE-SET" {
		if _, ok := cfg.RuleProvider[payload]; !ok {
			return false
		}
	}

	if ruleTypesNotTrialParsed[tp] {
		return true
	}

	return trialParseRule(tp, payload, target, params) == nil
}

func trialParseRule(tp, payload, target string, params []string) (err error) {
	defer func() {
		if recovered := recover(); recovered != nil {
			err = fmt.Errorf("parse panic: %v", recovered)
		}
	}()

	_, err = rules.ParseRule(tp, payload, target, params, nil)
	return err
}

// stripRemovedReferences clears references to pruned names that
// earlier processors or the profile itself wrote outside
// proxies/groups/rules: DNS "#proxy" pins (patchDnsAntiLeakPin),
// proxy-provider fetch proxy, and listener proxy. Only names that
// were actually removed are touched, so a pin to a provider node
// (not in the inline namespace) is left exactly as written.
func stripRemovedReferences(cfg *config.RawConfig, removedNames map[string]bool) {
	if len(removedNames) == 0 {
		return
	}

	cfg.DNS.NameServer = stripDnsPins(cfg.DNS.NameServer, removedNames)
	cfg.DNS.Fallback = stripDnsPins(cfg.DNS.Fallback, removedNames)

	for _, provider := range cfg.ProxyProvider {
		if proxy, ok := provider["proxy"].(string); ok && removedNames[proxy] {
			delete(provider, "proxy")
		}
	}
	for _, listener := range cfg.Listeners {
		if proxy, ok := listener["proxy"].(string); ok && removedNames[proxy] {
			delete(listener, "proxy")
		}
	}
}

func stripDnsPins(servers []string, removedNames map[string]bool) []string {
	out := make([]string, len(servers))
	for i, server := range servers {
		out[i] = stripDnsPin(server, removedNames)
	}
	return out
}

func stripDnsPin(server string, removedNames map[string]bool) string {
	hash := strings.Index(server, "#")
	if hash < 0 {
		return server
	}

	segments := strings.Split(server[hash+1:], "&")
	kept := segments[:0]
	changed := false
	for _, segment := range segments {
		// pinNameServers percent-encodes % and space in the
		// pinned name; decode before comparing.
		decoded := strings.NewReplacer("%20", " ", "%25", "%").Replace(segment)
		if segment != "" && !strings.Contains(segment, "=") && removedNames[decoded] {
			changed = true
			log.Warnln("subscription prune: DNS pin to removed proxy %s stripped", decoded)
			continue
		}
		kept = append(kept, segment)
	}
	if !changed {
		return server
	}
	if len(kept) == 0 {
		return server[:hash]
	}

	return server[:hash+1] + strings.Join(kept, "&")
}

// stringList normalises a YAML/JSON-decoded list value. ok=false
// means the value is present but not a list of strings.
func stringList(value any) (list []string, ok bool) {
	switch typed := value.(type) {
	case nil:
		return nil, true
	case []string:
		return typed, true
	case []any:
		list = make([]string, 0, len(typed))
		for _, entry := range typed {
			text, isString := entry.(string)
			if !isString {
				return nil, false
			}
			list = append(list, text)
		}
		return list, true
	default:
		return nil, false
	}
}

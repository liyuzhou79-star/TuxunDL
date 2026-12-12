package config

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	P "path"
	"strings"

	"github.com/dlclark/regexp2"

	"cfa/native/common"

	"github.com/metacubex/mihomo/common/utils"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
)

var processors = []processor{
	patchExternalController, // must before patchOverride, so we only apply ExternalController in Override settings
	patchOverride,
	patchTorEgress, // after patchOverride: reads the marker from the session override it just applied
	patchGeneral,
	patchProfile,
	patchDns,
	patchTun,
	patchListeners,
	patchCnDirectProviders, // before patchProviders: its paths get rewritten like any provider's
	patchProviders,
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

func patchDns(cfg *config.RawConfig, _ string) error {
	if !cfg.DNS.Enable {
		cfg.DNS = config.DefaultRawConfig().DNS
		cfg.DNS.Enable = true
		cfg.DNS.NameServer = defaultNameServers
		cfg.DNS.EnhancedMode = C.DNSFakeIP
		cfg.DNS.FakeIPRange = defaultFakeIPRange
		cfg.DNS.FakeIPFilter = defaultFakeIPFilter

		cfg.ClashForAndroid.AppendSystemDNS = true
	}

	if cfg.ClashForAndroid.AppendSystemDNS {
		cfg.DNS.NameServer = append(cfg.DNS.NameServer, "system://")
	}

	return nil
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
// ship in the APK and are extracted next to the profile's other
// providers by the Kotlin side before any parse; the RULE-SET lines
// themselves are spliced into config.yaml there too, after the
// user's custom rules. When the files are absent (extraction failed,
// or a validation parse of a profile that never carried the rules)
// the providers are simply not defined, so this can never be the
// reason a profile fails to load.
func patchCnDirectProviders(cfg *config.RawConfig, profileDir string) error {
	files := map[string]struct {
		behavior string
		file     string
	}{
		"tuxundl-cn-domain": {"domain", "geosite-cn.mrs"},
		"tuxundl-cn-ip":     {"ipcidr", "geoip-cn.mrs"},
	}

	for _, spec := range files {
		path := P.Join(profileDir, "providers", "tuxundl-cn", spec.file)

		if _, err := os.Stat(path); err != nil {
			// All or nothing: the injected rules reference both
			// providers, so defining only one would break the parse
			// the missing file was meant to degrade gracefully.
			log.Warnln("CN direct rule set %s missing, skipping CN direct providers", spec.file)
			return nil
		}
	}

	if cfg.RuleProvider == nil {
		cfg.RuleProvider = map[string]map[string]any{}
	}

	for name, spec := range files {
		cfg.RuleProvider[name] = map[string]any{
			"type":     "file",
			"behavior": spec.behavior,
			"format":   "mrs",
			"path":     "tuxundl-cn/" + spec.file,
		}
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
		return errors.New("profile does not contain `proxies` or `proxy-providers`")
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

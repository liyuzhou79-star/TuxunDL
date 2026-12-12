package config

import (
	"errors"
	"fmt"
	"os"
	P "path"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"

	"cfa/native/app"

	"github.com/metacubex/mihomo/common/yaml"
	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/hub"
	"github.com/metacubex/mihomo/log"
)

func logDns(cfg *config.RawConfig) {
	bytes, err := yaml.Marshal(&cfg.DNS)
	if err != nil {
		log.Warnln("Marshal dns: %s", err.Error())

		return
	}

	log.Infoln("dns:")

	for _, line := range strings.Split(string(bytes), "\n") {
		log.Infoln("  %s", line)
	}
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
		return nil, err
	}

	rawConfig, err := config.UnmarshalRawConfig(configData)
	if err != nil {
		return nil, err
	}

	if err := process(rawConfig, profilePath); err != nil {
		return nil, err
	}

	return rawConfig, nil
}

func Parse(rawConfig *config.RawConfig) (*config.Config, error) {
	cfg, err := config.ParseRawConfig(rawConfig)
	if err != nil {
		return nil, err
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
		log.Errorln("Load %s: %s", path, err.Error())

		return err
	}

	logDns(rawCfg)

	cfg, err := Parse(rawCfg)
	if err != nil {
		log.Errorln("Load %s: %s", path, err.Error())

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

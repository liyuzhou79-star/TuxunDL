package config

import (
	stdbytes "bytes"
	"compress/gzip"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	U "net/url"
	"os"
	P "path"
	"runtime"
	"strconv"
	"strings"
	"time"

	"cfa/native/app"
	"cfa/native/common"

	"github.com/metacubex/mihomo/adapter/provider"
	"github.com/metacubex/mihomo/common/yaml"
	clashHttp "github.com/metacubex/mihomo/component/http"
	RB "github.com/metacubex/mihomo/rules/bundle"
)

type Status struct {
	Action            string   `json:"action"`
	Args              []string `json:"args"`
	Progress          int      `json:"progress"`
	MaxProgress       int      `json:"max"`
	SubUpload         *int64   `json:"subUpload,omitempty"`
	SubDownload       *int64   `json:"subDownload,omitempty"`
	SubTotal          *int64   `json:"subTotal,omitempty"`
	SubExpire         *int64   `json:"subExpire,omitempty"`
	SubUpdateInterval *int64   `json:"subUpdateInterval,omitempty"`
}

type fetchHeader struct {
	SubscriptionUserInfo  string
	ProfileUpdateInterval string
	// ContentLength is the declared body size, -1 when unknown.
	// Checked against the fetch limit before anything is written
	// (#7); the streaming cap in writeFile is the real guard for
	// servers that lie or stream without a length.
	ContentLength int64
	// PrivateDirect is set when a proxy fetch was requested but the
	// target host is a private/loopback IP literal, so it went
	// direct on purpose (1.7.22): a LAN address never reaches the
	// ISP, and routing it through the proxy would just fail.
	PrivateDirect bool
}

// isPrivateIpHost reports whether host is an IP literal in a
// private, loopback or link-local range. Hostnames are never
// resolved here: resolving would leak the name to DNS and race the
// actual dial, so only literals qualify (1.7.22).
func isPrivateIpHost(host string) bool {
	ip := net.ParseIP(host)
	if ip == nil {
		return false
	}

	return ip.IsPrivate() || ip.IsLoopback() ||
		ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() ||
		ip.IsUnspecified()
}

// subscriptionUserAgent identifies us to panels as a clash.meta
// client (1.7.50): many panels only serve Clash YAML to UA
// strings they recognize and default everyone else to a base64
// node string. The app version stays in the string. Whatever
// format comes back, normalizeSubscription sniffs it, so the
// user's URL is never rewritten (flag/target params pass through
// untouched).
func subscriptionUserAgent() string {
	return "clash.meta/" + app.VersionName()
}

// maybeGunzip wraps a response body when the server used gzip.
// We ask for "Accept-Encoding: gzip" explicitly (so panels never
// force brotli/deflate bodies we cannot read), and an explicitly
// requested encoding is not auto-decoded by net/http, hence the
// manual wrap.
func maybeGunzip(body io.ReadCloser, contentEncoding string) (io.ReadCloser, error) {
	if !strings.Contains(strings.ToLower(contentEncoding), "gzip") {
		return body, nil
	}
	reader, err := gzip.NewReader(body)
	if err != nil {
		_ = body.Close()
		return nil, fmt.Errorf("下载订阅失败：服务器返回的压缩内容损坏，无法解开，请稍后重试（%s）", common.ScrubURLs(err.Error()))
	}
	return &gzipReadCloser{Reader: reader, body: body}, nil
}

type gzipReadCloser struct {
	*gzip.Reader
	body io.ReadCloser
}

func (g *gzipReadCloser) Close() error {
	_ = g.Reader.Close()
	return g.body.Close()
}

// openUrl fetches url. proxyPort > 0 dials through
// http://127.0.0.1:<proxyPort> (the running core's mixed listener,
// 1.7.22) and any proxy failure is returned as an error — it never
// falls back to a direct dial. proxyPort == 0 is the historical
// direct path. A private-IP host goes direct even with a proxy
// port set, flagged via fetchHeader.PrivateDirect.
func openUrl(ctx context.Context, url string, proxyPort int, proxyAuth string) (io.ReadCloser, fetchHeader, error) {
	parsed, err := U.Parse(url)
	if err != nil {
		return nil, fetchHeader{}, err
	}

	privateDirect := proxyPort > 0 && isPrivateIpHost(parsed.Hostname())

	if proxyPort > 0 && !privateDirect {
		proxyUrl := &U.URL{
			Scheme: "http",
			Host:   net.JoinHostPort("127.0.0.1", strconv.Itoa(proxyPort)),
		}
		if proxyAuth != "" {
			user, password, found := strings.Cut(proxyAuth, ":")
			if found {
				proxyUrl.User = U.UserPassword(user, password)
			} else {
				proxyUrl.User = U.User(user)
			}
		}

		client := &http.Client{
			Transport: &http.Transport{
				Proxy: http.ProxyURL(proxyUrl),
				DialContext: (&net.Dialer{
					Timeout: 30 * time.Second,
				}).DialContext,
				TLSHandshakeTimeout:   30 * time.Second,
				ResponseHeaderTimeout: 60 * time.Second,
			},
		}

		request, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
		if err != nil {
			return nil, fetchHeader{}, err
		}
		request.Header.Set("User-Agent", subscriptionUserAgent())
		request.Header.Set("Accept-Encoding", "gzip")

		response, err := client.Do(request)
		if err != nil {
			// http.Client wraps the failure in *url.Error carrying
			// the full subscription URL (token included, #12):
			// unwrap to the dial/proxy cause only.
			var urlErr *U.Error
			if errors.As(err, &urlErr) {
				err = urlErr.Err
			}
			return nil, fetchHeader{}, humanizeFetchError(err, "经代理拉取订阅失败")
		}

		if response.StatusCode != http.StatusOK {
			_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 4096))
			_ = response.Body.Close()
			return nil, fetchHeader{}, httpStatusError(response.StatusCode, true)
		}

		body, err := maybeGunzip(response.Body, response.Header.Get("Content-Encoding"))
		if err != nil {
			return nil, fetchHeader{}, err
		}

		return body, fetchHeader{
			SubscriptionUserInfo:  response.Header.Get("subscription-userinfo"),
			ProfileUpdateInterval: response.Header.Get("profile-update-interval"),
			ContentLength:         response.ContentLength,
		}, nil
	}

	response, err := clashHttp.HttpRequest(ctx, url, http.MethodGet, http.Header{
		"User-Agent":      {subscriptionUserAgent()},
		"Accept-Encoding": {"gzip"},
	}, nil)

	if err != nil {
		// Same unwrapping as the proxy branch: *url.Error carries
		// the full subscription URL, token included (#12).
		var urlErr *U.Error
		if errors.As(err, &urlErr) {
			err = urlErr.Err
		}
		return nil, fetchHeader{}, humanizeFetchError(err, "下载订阅失败")
	}

	// The direct branch used to skip the status check the proxy
	// branch had (1.7.50): 401/403/404/500 error pages were
	// written to config.yaml and failed later as YAML errors.
	if response.StatusCode != http.StatusOK {
		_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 4096))
		_ = response.Body.Close()
		return nil, fetchHeader{}, httpStatusError(response.StatusCode, false)
	}

	body, err := maybeGunzip(response.Body, response.Header.Get("Content-Encoding"))
	if err != nil {
		return nil, fetchHeader{}, err
	}

	return body, fetchHeader{
		SubscriptionUserInfo:  response.Header.Get("subscription-userinfo"),
		ProfileUpdateInterval: response.Header.Get("profile-update-interval"),
		ContentLength:         response.ContentLength,
		PrivateDirect:         privateDirect,
	}, nil
}

func openContent(url string) (io.ReadCloser, error) {
	return app.OpenContent(url)
}

// Download size caps (#7): a subscription config is at most a few
// MB and a rule/node provider tens of MB; anything past these is a
// broken or hostile source. Without a cap the 60s timeout was the
// only limit and a fast source could write gigabytes and fill the
// disk. maxConfigBytes lives in load.go, shared with the load path.
const maxProviderBytes = 64 << 20

func fetch(url *U.URL, file string, proxyPort int, proxyAuth string, limit int64) (fetchHeader, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()

	var reader io.ReadCloser
	var header fetchHeader
	var err error

	switch url.Scheme {
	case "http", "https":
		reader, header, err = openUrl(ctx, url.String(), proxyPort, proxyAuth)
	case "content":
		reader, err = openContent(url.String())
	default:
		err = fmt.Errorf("不支持这种链接（%s://），订阅链接应该是 http:// 或 https:// 开头的", url.Scheme)
	}

	if err != nil {
		return fetchHeader{}, err
	}

	defer reader.Close()

	if header.ContentLength > limit {
		return fetchHeader{}, fmt.Errorf("下载内容过大，超过 %d MB 上限，已取消下载", limit>>20)
	}

	return header, writeFile(file, reader, limit)
}

func writeFile(file string, reader io.Reader, limit int64) error {
	_ = os.MkdirAll(P.Dir(file), 0700)

	f, err := os.OpenFile(file, os.O_WRONLY|os.O_TRUNC|os.O_CREATE, 0600)
	if err != nil {
		return err
	}

	// One byte past the limit distinguishes "exactly at the cap"
	// from "over it" without ever writing more than limit+1 bytes.
	written, err := io.Copy(f, io.LimitReader(reader, limit+1))
	_ = f.Close()

	if err == nil && written > limit {
		err = fmt.Errorf("下载内容过大，超过 %d MB 上限，已取消下载", limit>>20)
	}

	if err != nil {
		_ = os.Remove(file)
	}

	return err
}

func parseProfileUpdateInterval(value string) (int64, bool) {
	hours, err := strconv.ParseInt(strings.TrimSpace(value), 10, 64)
	if err != nil {
		return 0, false
	}

	if hours <= 0 {
		return 0, true
	}

	interval := time.Duration(hours) * time.Hour
	if interval < 15*time.Minute {
		interval = 15 * time.Minute
	}

	return int64(interval / time.Millisecond), true
}

func reportSubscriptionInfo(header fetchHeader, reportStatus func(string)) {
	userinfo := header.SubscriptionUserInfo
	updateIntervalHeader := header.ProfileUpdateInterval
	if userinfo == "" && updateIntervalHeader == "" {
		return
	}

	status := Status{
		Action:      "SubscriptionInfo",
		Args:        []string{},
		Progress:    -1,
		MaxProgress: -1,
	}

	if userinfo != "" {
		info := provider.NewSubscriptionInfo(userinfo)
		expire := info.Expire * 1000
		status.SubUpload = &info.Upload
		status.SubDownload = &info.Download
		status.SubTotal = &info.Total
		status.SubExpire = &expire
	}

	if interval, ok := parseProfileUpdateInterval(updateIntervalHeader); ok {
		status.SubUpdateInterval = &interval
	}

	bytes, _ := json.Marshal(&status)
	reportStatus(string(bytes))
}

// providerFileUsable reports whether an existing provider file is
// worth keeping (#26). A fetch interrupted mid-write or a server
// error page saved as the provider used to be kept forever: the
// file existed, so it was never refetched, and every update then
// failed parsing it (or silently ran on broken rules). Empty
// files, HTML error pages, and YAML files that do not parse are
// unusable and get deleted and refetched by the caller. Binary
// (.mrs) and plain-text rule files only get the empty/HTML checks
// — their real validation is the config Parse after fetching.
func providerFileUsable(path string) bool {
	info, err := os.Stat(path)
	if err != nil || info.Size() == 0 {
		return false
	}

	// Providers can be tens of MB; only the head is inspected for
	// the HTML check, and YAML is only parsed whole when small
	// enough that a broken file is cheap to convict. A large YAML
	// file that is corrupt still fails the config Parse, as
	// before.
	head := make([]byte, 512)
	file, err := os.Open(path)
	if err != nil {
		return false
	}
	n, _ := file.Read(head)
	_ = file.Close()

	trimmed := strings.TrimSpace(string(head[:n]))
	if strings.HasPrefix(trimmed, "<") {
		return false
	}

	lower := strings.ToLower(path)
	if (strings.HasSuffix(lower, ".yaml") || strings.HasSuffix(lower, ".yml")) &&
		info.Size() <= maxConfigBytes {
		data, err := os.ReadFile(path)
		if err != nil {
			return false
		}

		var decoded any
		if err := yaml.Unmarshal(data, &decoded); err != nil {
			return false
		}
	}

	return true
}

// FetchAndValid fetches (when needed) and validates a profile.
// proxyPort > 0 routes every HTTP fetch in here — the config and
// its providers — through http://127.0.0.1:<proxyPort> with no
// direct fallback (1.7.22); private-IP hosts go direct and are
// flagged "private-direct" in the status args.
func FetchAndValid(
	path string,
	url string,
	force bool,
	proxyPort int,
	proxyAuth string,
	reportStatus func(string),
) error {
	configPath := P.Join(path, "config.yaml")

	if _, err := os.Stat(configPath); os.IsNotExist(err) || force {
		url, err := U.Parse(url)
		if err != nil {
			return err
		}

		args := []string{url.Host}
		if proxyPort > 0 && isPrivateIpHost(url.Hostname()) {
			// Note it in the result: this one went direct on
			// purpose (LAN address, nothing leaks to the ISP).
			args = append(args, "private-direct")
		}

		bytes, _ := json.Marshal(&Status{
			Action:      "FetchConfiguration",
			Args:        args,
			Progress:    -1,
			MaxProgress: -1,
		})

		reportStatus(string(bytes))

		// Download beside config.yaml and only replace it after
		// the body sniffed/converted cleanly (1.7.50), so a
		// failed update — HTML error page, unrecognized format,
		// zero nodes — leaves the previous config untouched.
		downloadPath := configPath + ".download"
		header, err := fetch(url, downloadPath, proxyPort, proxyAuth, maxConfigBytes)
		if err != nil {
			_ = os.Remove(downloadPath)
			return err
		}

		downloaded, err := os.ReadFile(downloadPath)
		_ = os.Remove(downloadPath)
		if err != nil {
			return fmt.Errorf("读取下载到的订阅失败：%s", common.ScrubURLs(err.Error()))
		}

		normalized, _, err := normalizeSubscription(downloaded)
		if err != nil {
			return err
		}

		if err := writeFile(configPath, stdbytes.NewReader(normalized), maxConfigBytes); err != nil {
			return fmt.Errorf("保存订阅失败：%s", common.ScrubURLs(err.Error()))
		}

		reportSubscriptionInfo(header, reportStatus)
	}

	defer runtime.GC()

	rawCfg, err := UnmarshalAndPatch(path)
	if err != nil {
		return err
	}

	// #11: collect provider fetch failures instead of discarding them
	// (the old `_, _ = fetch(url, ps)` reported success even when a
	// provider was missing). Every provider actually fetched here is
	// a critical one — remote URL set, local file missing — so any
	// single failure fails this whole update.
	var failed []string

	forEachProviders(rawCfg, func(index int, total int, name string, provider map[string]any, prefix string) {
		providerArgs := []string{name}
		if rawUrl, ok := provider["url"].(string); ok && proxyPort > 0 {
			if parsed, err := U.Parse(rawUrl); err == nil && isPrivateIpHost(parsed.Hostname()) {
				providerArgs = append(providerArgs, "private-direct")
			}
		}

		bytes, _ := json.Marshal(&Status{
			Action:      "FetchProviders",
			Args:        providerArgs,
			Progress:    index,
			MaxProgress: total,
		})

		reportStatus(string(bytes))

		u, uok := provider["url"]
		p, pok := provider["path"]

		if !uok || !pok {
			return
		}

		us, uok := u.(string)
		ps, pok := p.(string)

		if !uok || !pok {
			return
		}

		// #26: a provider URL that does not parse is a failed
		// provider, not a silent skip — the old code returned
		// here and the update reported success without it.
		url, err := U.Parse(us)
		if err != nil {
			kind := "节点"
			if prefix == RULES {
				kind = "规则"
			}
			failed = append(failed, name+"（"+kind+"）：链接格式不对，无法下载")
			return
		}

		// #26: keep an existing file only when it is usable; a
		// bad/empty one is deleted and refetched below instead of
		// poisoning every later update.
		if _, err := os.Stat(ps); err == nil {
			if providerFileUsable(ps) {
				return
			}

			_ = os.Remove(ps)
		}

		if prefix == RULES {
			if pib, uok := provider["path-in-bundle"]; uok {
				if pib, uok := pib.(string); uok && pib != "" {
					// actually, we don't need to extract the file here; the core will do it.
					// however, due to historical reasons, CMFA fetches provider content when loading profile,
					// so we maintain consistency with the old behavior.
					if file, err := RB.Open(pib); err == nil {
						defer file.Close()
						if err := writeFile(ps, file, maxProviderBytes); err == nil {
							return
						}
					}
				}
			}
		}

		if _, err := fetch(url, ps, proxyPort, proxyAuth, maxProviderBytes); err != nil {
			// #11: record the provider name (and its kind) and keep
			// fetching the rest; the error text must never contain the
			// URL (it may carry a token, #12).
			kind := "节点"
			if prefix == RULES {
				kind = "规则"
			}
			// Carry the (scrubbed, humanized) underlying cause so
			// the user can tell a dead link from a network hiccup.
			failed = append(failed, name+"（"+kind+"）："+humanizeFetchError(err, "").Error())
		}
	})

	// #11: any fetched provider failing fails this update — do not
	// go on to Verifying / Parse and report success.
	if len(failed) > 0 {
		return fmt.Errorf("provider 拉取失败：%s", strings.Join(failed, "、"))
	}

	// First import: provider files fetched just above did not exist
	// when process() pruned, so a bad node inside one would fail
	// this first Parse whole. Prune the now-existing provider
	// files before Parse (already-pruned files are a no-op), so
	// the good nodes import on the first try too. A provider file
	// that is not parseable at all is left untouched and Parse
	// keeps failing the update, as before.
	pruneReport, err := pruneFetchedProviderFiles(rawCfg, path)
	if err != nil {
		return err
	}

	bytes, _ := json.Marshal(&Status{
		Action:      "Verifying",
		Args:        []string{},
		Progress:    0xffff,
		MaxProgress: 0xffff,
	})

	reportStatus(string(bytes))

	cfg, err := Parse(rawCfg)
	if err != nil {
		return err
	}

	destroyProviders(cfg)

	// Skipped nodes must be said out loud, not swallowed: forward
	// the prune summary as its own status, only now that the
	// import/update has actually succeeded. Load never emits this,
	// so the same report cannot re-pop on every start. The Kotlin
	// side intercepts it (like SubscriptionInfo) and shows it as a
	// snackbar / in the update-completed notification.
	if pruneReport.Message != "" {
		bytes, _ := json.Marshal(&Status{
			Action:      "PruneReport",
			Args:        []string{pruneReport.Message},
			Progress:    -1,
			MaxProgress: -1,
		})

		reportStatus(string(bytes))
	}

	return nil
}

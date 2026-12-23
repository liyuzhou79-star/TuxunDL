package config

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"net"
	"os"
	"regexp"
	"strings"
	"unicode"

	"cfa/native/common"
)

// Human-readable error translation (1.7.50). Import failures used
// to surface raw Go/mihomo English strings in a Snackbar. Every
// error leaving fetch/load now leads with what happened and what
// to do, keeps the key detail (HTTP code, YAML line) after it,
// and is URL-scrubbed so subscription tokens never reach the UI
// or the log (#12/#25).

// hasCJK reports whether a message is already human-written
// Chinese (ours or the process layer's); those pass through with
// only URL scrubbing applied.
func hasCJK(text string) bool {
	for _, r := range text {
		if unicode.Is(unicode.Han, r) {
			return true
		}
	}
	return false
}

// humanizeFetchError classifies a download failure under the
// given subject prefix ("下载订阅失败" / "经代理拉取订阅失败" /
// "" when the caller already named the failing item).
func humanizeFetchError(err error, prefix string) error {
	if err == nil {
		return nil
	}
	detail := common.ScrubURLs(err.Error())
	if hasCJK(detail) {
		return errors.New(detail)
	}
	if prefix != "" {
		prefix += "："
	}

	var dnsErr *net.DNSError
	var certErr x509.CertificateInvalidError
	var hostErr x509.HostnameError
	var authorityErr x509.UnknownAuthorityError
	var recordErr tls.RecordHeaderError

	switch {
	case errors.Is(err, context.DeadlineExceeded) || os.IsTimeout(err) ||
		strings.Contains(detail, "deadline exceeded") ||
		strings.Contains(detail, "i/o timeout") ||
		strings.Contains(detail, "TLS handshake timeout") ||
		strings.Contains(detail, "timeout awaiting response headers"):
		return fmt.Errorf("%s连接超时，服务器没有响应。可能是网络不通或链接已失效，稍后重试或换个网络再试（%s）", prefix, detail)
	case errors.As(err, &dnsErr) || strings.Contains(detail, "no such host") ||
		strings.Contains(detail, "server misbehaving"):
		return fmt.Errorf("%s域名解析失败，找不到这个订阅服务器。链接可能已失效，请到机场后台重新复制（%s）", prefix, detail)
	case errors.As(err, &certErr) || errors.As(err, &hostErr) ||
		errors.As(err, &authorityErr) || errors.As(err, &recordErr) ||
		strings.Contains(detail, "certificate") ||
		strings.Contains(detail, "tls:"):
		return fmt.Errorf("%s服务器证书校验失败，连接不安全已中止。可能是链接域名已更换，请到机场后台重新复制订阅链接（%s）", prefix, detail)
	case strings.Contains(detail, "connection refused"):
		return fmt.Errorf("%s服务器拒绝连接，订阅服务可能已停用或链接已失效（%s）", prefix, detail)
	case strings.Contains(detail, "connection reset") ||
		strings.Contains(detail, "broken pipe") ||
		strings.Contains(detail, "unexpected EOF") ||
		strings.Contains(detail, "EOF"):
		return fmt.Errorf("%s连接被中断，下载没完成。稍后重试，或换个网络再试（%s）", prefix, detail)
	case strings.Contains(detail, "no route to host") ||
		strings.Contains(detail, "network is unreachable") ||
		strings.Contains(detail, "dial tcp"):
		return fmt.Errorf("%s连不上订阅服务器，请检查网络后重试（%s）", prefix, detail)
	default:
		return fmt.Errorf("%s%s", prefix, detail)
	}
}

// httpStatusError turns a non-200 download response into a
// human-readable error; 403/404/5xx get distinct explanations.
func httpStatusError(statusCode int, viaProxy bool) error {
	prefix := "下载订阅失败："
	if viaProxy {
		prefix = "经代理拉取订阅失败："
	}
	switch {
	case statusCode == 401 || statusCode == 403:
		return fmt.Errorf("%sHTTP %d，服务器拒绝了这次下载，链接可能已过期、被重置，或流量已用完，请到机场后台重新复制订阅链接", prefix, statusCode)
	case statusCode == 404:
		return fmt.Errorf("%sHTTP %d，订阅链接不存在，机场可能已更换链接，请到后台重新复制", prefix, statusCode)
	case statusCode == 429:
		return fmt.Errorf("%sHTTP %d，下载太频繁被服务器限流了，稍等一会儿再更新", prefix, statusCode)
	case statusCode >= 500:
		return fmt.Errorf("%sHTTP %d，机场服务器出错了，不是链接的问题，稍后重试", prefix, statusCode)
	default:
		return fmt.Errorf("%sHTTP %d，服务器没有正常返回订阅内容，请稍后重试或重新复制链接", prefix, statusCode)
	}
}

var yamlLinePattern = regexp.MustCompile(`line (\d+)`)

// humanizeYAMLError explains a YAML syntax error with its line.
func humanizeYAMLError(err error) error {
	detail := common.ScrubURLs(err.Error())
	if match := yamlLinePattern.FindStringSubmatch(detail); match != nil {
		return fmt.Errorf("订阅内容格式有误：第 %s 行附近写错了，无法解析。请到机场后台重新复制链接，或换用 Clash/mihomo 格式的链接（%s）", match[1], detail)
	}
	return fmt.Errorf("订阅内容格式有误，无法解析。请到机场后台重新复制链接，或换用 Clash/mihomo 格式的链接（%s）", detail)
}

// humanizeConfigError translates config parse/validation errors
// from mihomo and the process layer.
func humanizeConfigError(err error) error {
	if err == nil {
		return nil
	}
	detail := common.ScrubURLs(err.Error())
	if hasCJK(detail) {
		return errors.New(detail)
	}

	switch {
	case strings.Contains(detail, "does not contain `proxies` or `proxy-providers`") ||
		strings.Contains(detail, "does not contain 'proxies' or 'proxy-providers'"):
		return fmt.Errorf("这份订阅里没有节点（没有 proxies 或 proxy-providers），请确认链接没复制错，或在机场后台换用 Clash/mihomo 格式的链接")
	case strings.Contains(detail, "decrypt config error") ||
		strings.Contains(detail, "age:") ||
		strings.Contains(detail, "no identity matched"):
		return fmt.Errorf("这份订阅是加密的（age），但解密失败，请检查设置的解密密钥是否正确（%s）", detail)
	case strings.Contains(detail, "yaml:") || yamlLinePattern.MatchString(detail):
		return humanizeYAMLError(err)
	default:
		return fmt.Errorf("订阅内容无法使用：%s", detail)
	}
}

package config

import (
	"strconv"
	"strings"
)

// Surge / Quantumult X conversion (1.7.50). Handles the common
// node lines of a Surge [Proxy] section and Quantumult X
// server_local entries; group/rule sections are ignored and the
// converted config gets the standard select + url-test groups.
// Unconvertible lines are skipped and counted.

// convertSurgeLike returns found=false when the body contains
// neither a Surge [Proxy] section nor Quantumult X server lines,
// so the caller keeps sniffing other formats.
func convertSurgeLike(text string) (proxies []map[string]any, skipped int, found bool) {
	lines := strings.Split(text, "\n")
	section := ""
	for _, raw := range lines {
		line := strings.TrimSpace(raw)
		if line == "" || strings.HasPrefix(line, "#") || strings.HasPrefix(line, ";") || strings.HasPrefix(line, "//") {
			continue
		}
		if strings.HasPrefix(line, "[") && strings.HasSuffix(line, "]") {
			section = strings.ToLower(strings.TrimSpace(line[1 : len(line)-1]))
			if section == "proxy" || section == "server_local" {
				found = true
			}
			continue
		}
		switch section {
		case "proxy":
			proxy, ok := parseSurgeProxyLine(line)
			if !ok {
				skipped++
				continue
			}
			proxies = append(proxies, proxy)
		case "server_local":
			proxy, ok := parseQuantumultLine(line)
			if !ok {
				skipped++
				continue
			}
			proxies = append(proxies, proxy)
		default:
			// Bare Quantumult X lines without the section header
			// are common in subscription fragments.
			if isQuantumultLine(line) {
				found = true
				proxy, ok := parseQuantumultLine(line)
				if !ok {
					skipped++
					continue
				}
				proxies = append(proxies, proxy)
			}
		}
	}
	return proxies, skipped, found
}

// splitCommaFields splits on commas that are not inside quotes.
func splitCommaFields(line string) []string {
	fields := []string{}
	var current strings.Builder
	inQuotes := false
	for _, r := range line {
		switch {
		case r == '"':
			inQuotes = !inQuotes
			current.WriteRune(r)
		case r == ',' && !inQuotes:
			fields = append(fields, strings.TrimSpace(current.String()))
			current.Reset()
		default:
			current.WriteRune(r)
		}
	}
	fields = append(fields, strings.TrimSpace(current.String()))
	return fields
}

func unquote(value string) string {
	value = strings.TrimSpace(value)
	if len(value) >= 2 && value[0] == '"' && value[len(value)-1] == '"' {
		if unquoted, err := strconv.Unquote(value); err == nil {
			return unquoted
		}
		return value[1 : len(value)-1]
	}
	return value
}

// parseKeyValues parses the trailing key=value fields shared by
// Surge and Quantumult X lines. Keys are lower-cased.
func parseKeyValues(fields []string) map[string]string {
	values := map[string]string{}
	for _, field := range fields {
		key, value, found := strings.Cut(field, "=")
		if !found {
			continue
		}
		values[strings.ToLower(strings.TrimSpace(key))] = unquote(value)
	}
	return values
}

func surgeBool(values map[string]string, key string) bool {
	value := strings.ToLower(values[key])
	return value == "true" || value == "1" || value == "yes"
}

// parseSurgeProxyLine parses `Name = type, server, port, k=v...`.
func parseSurgeProxyLine(line string) (map[string]any, bool) {
	name, rest, found := strings.Cut(line, "=")
	if !found {
		return nil, false
	}
	name = strings.TrimSpace(name)
	fields := splitCommaFields(rest)
	if len(fields) < 3 {
		return nil, false
	}
	proxyType := strings.ToLower(strings.TrimSpace(fields[0]))
	server := strings.TrimSpace(fields[1])
	port, err := strconv.Atoi(strings.TrimSpace(fields[2]))
	if err != nil || server == "" {
		return nil, false
	}
	values := parseKeyValues(fields[3:])

	proxy := map[string]any{"name": name, "server": server, "port": port}
	applySurgeCommon(proxy, values)

	switch proxyType {
	case "ss", "shadowsocks":
		proxy["type"] = "ss"
		proxy["cipher"] = firstNonEmpty(values["encrypt-method"], values["method"], values["cipher"])
		proxy["password"] = values["password"]
		if obfs := values["obfs"]; obfs != "" {
			proxy["plugin"] = "obfs"
			opts := map[string]any{"mode": obfs}
			if host := values["obfs-host"]; host != "" {
				opts["host"] = host
			}
			proxy["plugin-opts"] = opts
		}
	case "vmess":
		proxy["type"] = "vmess"
		proxy["uuid"] = firstNonEmpty(values["uuid"], values["username"])
		proxy["cipher"] = firstNonEmpty(values["encrypt-method"], "auto")
		if alterID, err := strconv.Atoi(values["alter-id"]); err == nil {
			proxy["alterId"] = alterID
		}
		applySurgeTLS(proxy, values, "servername")
		applySurgeTransport(proxy, values)
	case "vless":
		proxy["type"] = "vless"
		proxy["uuid"] = firstNonEmpty(values["uuid"], values["username"])
		if flow := values["flow"]; flow != "" {
			proxy["flow"] = flow
		}
		applySurgeTLS(proxy, values, "servername")
		applySurgeTransport(proxy, values)
	case "trojan":
		proxy["type"] = "trojan"
		proxy["password"] = values["password"]
		applySurgeTLS(proxy, values, "sni")
		delete(proxy, "tls")
		applySurgeTransport(proxy, values)
	case "http", "https":
		proxy["type"] = "http"
		proxy["username"] = values["username"]
		proxy["password"] = values["password"]
		if proxyType == "https" || surgeBool(values, "tls") {
			proxy["tls"] = true
		}
		applySurgeTLS(proxy, values, "sni")
	case "socks5", "socks5-tls":
		proxy["type"] = "socks5"
		proxy["username"] = values["username"]
		proxy["password"] = values["password"]
		if proxyType == "socks5-tls" || surgeBool(values, "tls") {
			proxy["tls"] = true
			applySurgeTLS(proxy, values, "sni")
		}
	case "tuic":
		proxy["type"] = "tuic"
		proxy["uuid"] = firstNonEmpty(values["uuid"], values["username"])
		proxy["password"] = values["password"]
		if alpn := values["alpn"]; alpn != "" {
			proxy["alpn"] = sbAnyList(strings.Split(alpn, ","))
		}
		applySurgeTLS(proxy, values, "sni")
		delete(proxy, "tls")
	case "hysteria2", "hy2":
		proxy["type"] = "hysteria2"
		proxy["password"] = values["password"]
		if up := values["upload-bandwidth"]; up != "" {
			proxy["up"] = up
		}
		if down := values["download-bandwidth"]; down != "" {
			proxy["down"] = down
		}
		applySurgeTLS(proxy, values, "sni")
		delete(proxy, "tls")
	case "anytls":
		proxy["type"] = "anytls"
		proxy["password"] = values["password"]
		applySurgeTLS(proxy, values, "sni")
		delete(proxy, "tls")
	case "snell":
		proxy["type"] = "snell"
		proxy["psk"] = values["psk"]
		if version, err := strconv.Atoi(values["version"]); err == nil {
			proxy["version"] = version
		}
		if obfs := values["obfs"]; obfs != "" {
			opts := map[string]any{"mode": obfs}
			if host := values["obfs-host"]; host != "" {
				opts["host"] = host
			}
			proxy["obfs-opts"] = opts
		}
	default:
		// direct/reject/wireguard(section-based)/unknown types.
		return nil, false
	}
	return proxy, true
}

// applySurgeCommon maps fields shared across Surge types.
func applySurgeCommon(proxy map[string]any, values map[string]string) {
	if surgeBool(values, "udp-relay") {
		proxy["udp"] = true
	}
	if fingerprint := firstNonEmpty(values["server-cert-fingerprint-sha256"], values["fingerprint"]); fingerprint != "" {
		proxy["fingerprint"] = fingerprint
	}
}

// applySurgeTLS maps tls/sni/skip-cert-verify/reality fields.
// vmess/vless name the SNI field servername, the rest sni.
func applySurgeTLS(proxy map[string]any, values map[string]string, serverNameKey string) {
	if surgeBool(values, "tls") {
		proxy["tls"] = true
	}
	if sni := firstNonEmpty(values["sni"], values["servername"]); sni != "" {
		proxy[serverNameKey] = sni
		proxy["tls"] = true
	}
	if surgeBool(values, "skip-cert-verify") {
		proxy["skip-cert-verify"] = true
	}
	if publicKey := values["public-key"]; publicKey != "" {
		opts := map[string]any{"public-key": publicKey}
		if shortID := values["short-id"]; shortID != "" {
			opts["short-id"] = shortID
		}
		proxy["reality-opts"] = opts
		proxy["tls"] = true
	}
}

// applySurgeTransport maps ws/grpc fields.
func applySurgeTransport(proxy map[string]any, values map[string]string) {
	if surgeBool(values, "ws") {
		proxy["network"] = "ws"
		opts := map[string]any{}
		if path := values["ws-path"]; path != "" {
			opts["path"] = path
		}
		if headers := values["ws-headers"]; headers != "" {
			parsed := map[string]any{}
			for _, pair := range strings.Split(headers, "|") {
				key, value, found := strings.Cut(pair, ":")
				if found {
					parsed[strings.TrimSpace(key)] = strings.TrimSpace(value)
				}
			}
			if len(parsed) > 0 {
				opts["headers"] = parsed
			}
		}
		if len(opts) > 0 {
			proxy["ws-opts"] = opts
		}
		return
	}
	if serviceName := values["grpc-service-name"]; serviceName != "" {
		proxy["network"] = "grpc"
		proxy["grpc-opts"] = map[string]any{"grpc-service-name": serviceName}
	}
}

var quantumultTypes = map[string]bool{
	"shadowsocks": true, "vmess": true, "vless": true,
	"trojan": true, "http": true, "socks5": true,
	"anytls": true, "hysteria2": true, "tuic": true,
}

// isQuantumultLine reports whether a bare line looks like a
// Quantumult X server entry: `type=host:port, ..., tag=Name`.
func isQuantumultLine(line string) bool {
	proxyType, rest, found := strings.Cut(line, "=")
	if !found || !quantumultTypes[strings.ToLower(strings.TrimSpace(proxyType))] {
		return false
	}
	return strings.Contains(rest, "tag=") || strings.Contains(rest, "password=") || strings.Contains(rest, "method=")
}

// parseQuantumultLine parses `type=host:port, k=v, ..., tag=Name`.
func parseQuantumultLine(line string) (map[string]any, bool) {
	fields := splitCommaFields(line)
	if len(fields) < 2 {
		return nil, false
	}
	proxyType, hostPort, found := strings.Cut(fields[0], "=")
	if !found {
		return nil, false
	}
	proxyType = strings.ToLower(strings.TrimSpace(proxyType))
	host, portText, found := strings.Cut(strings.TrimSpace(hostPort), ":")
	if !found {
		return nil, false
	}
	port, err := strconv.Atoi(strings.TrimSpace(portText))
	if err != nil || host == "" {
		return nil, false
	}
	values := parseKeyValues(fields[1:])

	proxy := map[string]any{
		"name":   values["tag"],
		"server": host,
		"port":   port,
	}
	if surgeBool(values, "udp-relay") {
		proxy["udp"] = true
	}
	if values["tls-verification"] == "false" {
		proxy["skip-cert-verify"] = true
	}
	// Quantumult X obfs doubles as the transport selector.
	obfs := strings.ToLower(values["obfs"])
	applyQuantumultTransport := func(serverNameKey string) {
		switch obfs {
		case "ws", "wss":
			proxy["network"] = "ws"
			opts := map[string]any{}
			if path := values["obfs-uri"]; path != "" {
				opts["path"] = path
			}
			if host := values["obfs-host"]; host != "" {
				opts["headers"] = map[string]any{"Host": host}
				if _, taken := proxy[serverNameKey]; !taken {
					proxy[serverNameKey] = host
				}
			}
			if len(opts) > 0 {
				proxy["ws-opts"] = opts
			}
			if obfs == "wss" {
				proxy["tls"] = true
			}
		case "tls", "over-tls":
			proxy["tls"] = true
			if host := values["obfs-host"]; host != "" {
				if _, taken := proxy[serverNameKey]; !taken {
					proxy[serverNameKey] = host
				}
			}
		}
	}

	switch proxyType {
	case "shadowsocks":
		proxy["type"] = "ss"
		proxy["cipher"] = values["method"]
		proxy["password"] = values["password"]
		switch obfs {
		case "http", "tls":
			proxy["plugin"] = "obfs"
			opts := map[string]any{"mode": obfs}
			if host := values["obfs-host"]; host != "" {
				opts["host"] = host
			}
			proxy["plugin-opts"] = opts
			delete(proxy, "skip-cert-verify")
		case "ws", "wss":
			proxy["plugin"] = "v2ray-plugin"
			opts := map[string]any{"mode": "websocket"}
			if host := values["obfs-host"]; host != "" {
				opts["host"] = host
			}
			if path := values["obfs-uri"]; path != "" {
				opts["path"] = path
			}
			if obfs == "wss" {
				opts["tls"] = true
			}
			proxy["plugin-opts"] = opts
			delete(proxy, "skip-cert-verify")
		}
	case "vmess":
		proxy["type"] = "vmess"
		proxy["uuid"] = values["password"]
		proxy["cipher"] = firstNonEmpty(values["method"], "auto")
		applyQuantumultTransport("servername")
	case "vless":
		proxy["type"] = "vless"
		proxy["uuid"] = values["password"]
		applyQuantumultTransport("servername")
	case "trojan":
		proxy["type"] = "trojan"
		proxy["password"] = values["password"]
		if host := values["obfs-host"]; host != "" {
			proxy["sni"] = host
		}
		applyQuantumultTransport("sni")
		delete(proxy, "tls")
	case "http":
		proxy["type"] = "http"
		proxy["username"] = values["username"]
		proxy["password"] = values["password"]
		applyQuantumultTransport("sni")
	case "socks5":
		proxy["type"] = "socks5"
		proxy["username"] = values["username"]
		proxy["password"] = values["password"]
	case "anytls":
		proxy["type"] = "anytls"
		proxy["password"] = values["password"]
		if host := values["obfs-host"]; host != "" {
			proxy["sni"] = host
		}
	case "hysteria2":
		proxy["type"] = "hysteria2"
		proxy["password"] = values["password"]
		if host := values["obfs-host"]; host != "" {
			proxy["sni"] = host
		}
	case "tuic":
		proxy["type"] = "tuic"
		proxy["uuid"] = values["username"]
		proxy["password"] = values["password"]
	default:
		return nil, false
	}
	return proxy, true
}

func firstNonEmpty(values ...string) string {
	for _, value := range values {
		if value != "" {
			return value
		}
	}
	return ""
}

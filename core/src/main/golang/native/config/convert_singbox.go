package config

import (
	"encoding/json"
	"strconv"
	"strings"
)

// sing-box JSON conversion (1.7.50). Only the common outbound
// types are mapped to mihomo proxies; selector/urltest/direct/
// block/dns outbounds and anything unknown are skipped and
// counted, never fatal by themselves.

type singBoxConfig struct {
	Outbounds []map[string]any `json:"outbounds"`
	Endpoints []map[string]any `json:"endpoints"`
}

// convertSingBox parses a sing-box config body. found=false means
// the body is not sing-box shaped at all (no outbounds/endpoints),
// so the caller should keep sniffing other formats.
func convertSingBox(data []byte) (proxies []map[string]any, skipped int, found bool) {
	var cfg singBoxConfig
	decoder := json.NewDecoder(strings.NewReader(string(data)))
	decoder.UseNumber()
	if err := decoder.Decode(&cfg); err != nil {
		return nil, 0, false
	}
	if len(cfg.Outbounds) == 0 && len(cfg.Endpoints) == 0 {
		return nil, 0, false
	}

	for _, outbound := range cfg.Outbounds {
		proxy, ok := convertSingBoxOutbound(outbound)
		if !ok {
			skipped++
			continue
		}
		proxies = append(proxies, proxy)
	}
	// Newer sing-box puts WireGuard in endpoints with peers.
	for _, endpoint := range cfg.Endpoints {
		proxy, ok := convertSingBoxEndpoint(endpoint)
		if !ok {
			skipped++
			continue
		}
		proxies = append(proxies, proxy)
	}
	return proxies, skipped, true
}

func sbString(m map[string]any, key string) string {
	value, _ := m[key].(string)
	return value
}

func sbBool(m map[string]any, key string) bool {
	value, _ := m[key].(bool)
	return value
}

func sbInt(m map[string]any, key string) (int, bool) {
	switch value := m[key].(type) {
	case json.Number:
		n, err := value.Int64()
		return int(n), err == nil
	case float64:
		return int(value), true
	case string:
		n, err := strconv.Atoi(value)
		return n, err == nil
	}
	return 0, false
}

func sbMap(m map[string]any, key string) map[string]any {
	value, _ := m[key].(map[string]any)
	return value
}

func sbStringList(m map[string]any, key string) []string {
	raw, ok := m[key].([]any)
	if !ok {
		if single := sbString(m, key); single != "" {
			return []string{single}
		}
		return nil
	}
	list := make([]string, 0, len(raw))
	for _, item := range raw {
		if s, ok := item.(string); ok && s != "" {
			list = append(list, s)
		}
	}
	return list
}

func sbAnyList(list []string) []any {
	out := make([]any, 0, len(list))
	for _, item := range list {
		out = append(out, item)
	}
	return out
}

// sbBase fills name/server/port shared by most outbound types.
func sbBase(outbound map[string]any, proxyType string) map[string]any {
	proxy := map[string]any{
		"name":   sbString(outbound, "tag"),
		"type":   proxyType,
		"server": sbString(outbound, "server"),
	}
	if port, ok := sbInt(outbound, "server_port"); ok {
		proxy["port"] = port
	}
	return proxy
}

// sbApplyTLS maps a sing-box tls block onto the mihomo field
// names for the given protocol family: vmess/vless use
// servername, the rest use sni.
func sbApplyTLS(proxy, outbound map[string]any, serverNameKey string) {
	tls := sbMap(outbound, "tls")
	if tls == nil || !sbBool(tls, "enabled") {
		return
	}
	proxy["tls"] = true
	if serverName := sbString(tls, "server_name"); serverName != "" {
		proxy[serverNameKey] = serverName
	}
	if sbBool(tls, "insecure") {
		proxy["skip-cert-verify"] = true
	}
	if alpn := sbStringList(tls, "alpn"); len(alpn) > 0 {
		proxy["alpn"] = sbAnyList(alpn)
	}
	if utls := sbMap(tls, "utls"); utls != nil && sbBool(utls, "enabled") {
		if fingerprint := sbString(utls, "fingerprint"); fingerprint != "" {
			proxy["client-fingerprint"] = fingerprint
		}
	}
	if reality := sbMap(tls, "reality"); reality != nil && sbBool(reality, "enabled") {
		opts := map[string]any{}
		if publicKey := sbString(reality, "public_key"); publicKey != "" {
			opts["public-key"] = publicKey
		}
		if shortID := sbString(reality, "short_id"); shortID != "" {
			opts["short-id"] = shortID
		}
		if len(opts) > 0 {
			proxy["reality-opts"] = opts
		}
	}
}

// sbApplyTransport maps a sing-box transport block (ws/grpc/http/
// httpupgrade/quic) onto mihomo network + *-opts.
func sbApplyTransport(proxy, outbound map[string]any) {
	transport := sbMap(outbound, "transport")
	if transport == nil {
		return
	}
	switch sbString(transport, "type") {
	case "ws":
		proxy["network"] = "ws"
		opts := map[string]any{}
		if path := sbString(transport, "path"); path != "" {
			opts["path"] = path
		}
		if headers := sbMap(transport, "headers"); len(headers) > 0 {
			clean := map[string]any{}
			for key, value := range headers {
				if s, ok := value.(string); ok {
					clean[key] = s
				}
			}
			if len(clean) > 0 {
				opts["headers"] = clean
			}
		}
		if len(opts) > 0 {
			proxy["ws-opts"] = opts
		}
	case "grpc":
		proxy["network"] = "grpc"
		if serviceName := sbString(transport, "service_name"); serviceName != "" {
			proxy["grpc-opts"] = map[string]any{"grpc-service-name": serviceName}
		}
	case "http":
		// sing-box "http" transport is HTTP/2 in mihomo terms.
		proxy["network"] = "h2"
		opts := map[string]any{}
		if path := sbString(transport, "path"); path != "" {
			opts["path"] = path
		}
		if hosts := sbStringList(transport, "host"); len(hosts) > 0 {
			opts["host"] = sbAnyList(hosts)
		}
		if len(opts) > 0 {
			proxy["h2-opts"] = opts
		}
	case "httpupgrade":
		proxy["network"] = "ws"
		opts := map[string]any{"v2ray-http-upgrade": true}
		if path := sbString(transport, "path"); path != "" {
			opts["path"] = path
		}
		if host := sbString(transport, "host"); host != "" {
			opts["headers"] = map[string]any{"Host": host}
		}
		proxy["ws-opts"] = opts
	case "quic":
		proxy["network"] = "quic"
	}
}

func convertSingBoxOutbound(outbound map[string]any) (map[string]any, bool) {
	switch sbString(outbound, "type") {
	case "shadowsocks":
		proxy := sbBase(outbound, "ss")
		proxy["cipher"] = sbString(outbound, "method")
		proxy["password"] = sbString(outbound, "password")
		if plugin := sbString(outbound, "plugin"); plugin != "" {
			proxy["plugin"] = plugin
			if opts := parsePluginOpts(sbString(outbound, "plugin_opts")); len(opts) > 0 {
				proxy["plugin-opts"] = opts
			}
		}
		if sbBool(outbound, "udp_over_tcp") {
			proxy["udp-over-tcp"] = true
		}
		return proxy, true

	case "vmess":
		proxy := sbBase(outbound, "vmess")
		proxy["uuid"] = sbString(outbound, "uuid")
		cipher := sbString(outbound, "security")
		if cipher == "" {
			cipher = "auto"
		}
		proxy["cipher"] = cipher
		if alterID, ok := sbInt(outbound, "alter_id"); ok {
			proxy["alterId"] = alterID
		}
		sbApplyTLS(proxy, outbound, "servername")
		sbApplyTransport(proxy, outbound)
		return proxy, true

	case "vless":
		proxy := sbBase(outbound, "vless")
		proxy["uuid"] = sbString(outbound, "uuid")
		if flow := sbString(outbound, "flow"); flow != "" {
			proxy["flow"] = flow
		}
		sbApplyTLS(proxy, outbound, "servername")
		sbApplyTransport(proxy, outbound)
		return proxy, true

	case "trojan":
		proxy := sbBase(outbound, "trojan")
		proxy["password"] = sbString(outbound, "password")
		sbApplyTLS(proxy, outbound, "sni")
		delete(proxy, "tls") // trojan is always TLS in mihomo
		sbApplyTransport(proxy, outbound)
		return proxy, true

	case "hysteria":
		proxy := sbBase(outbound, "hysteria")
		if auth := sbString(outbound, "auth_str"); auth != "" {
			proxy["auth-str"] = auth
		} else if auth := sbString(outbound, "auth"); auth != "" {
			proxy["auth-str"] = auth
		}
		if up, ok := sbInt(outbound, "up_mbps"); ok {
			proxy["up"] = strconv.Itoa(up)
		}
		if down, ok := sbInt(outbound, "down_mbps"); ok {
			proxy["down"] = strconv.Itoa(down)
		}
		if obfs := sbString(outbound, "obfs"); obfs != "" {
			proxy["obfs"] = obfs
		}
		sbApplyTLS(proxy, outbound, "sni")
		delete(proxy, "tls")
		return proxy, true

	case "hysteria2":
		proxy := sbBase(outbound, "hysteria2")
		proxy["password"] = sbString(outbound, "password")
		if up, ok := sbInt(outbound, "up_mbps"); ok {
			proxy["up"] = strconv.Itoa(up)
		}
		if down, ok := sbInt(outbound, "down_mbps"); ok {
			proxy["down"] = strconv.Itoa(down)
		}
		if obfs := sbMap(outbound, "obfs"); obfs != nil {
			if obfsType := sbString(obfs, "type"); obfsType != "" {
				proxy["obfs"] = obfsType
			}
			if obfsPassword := sbString(obfs, "password"); obfsPassword != "" {
				proxy["obfs-password"] = obfsPassword
			}
		}
		if ports := sbStringList(outbound, "server_ports"); len(ports) > 0 {
			proxy["ports"] = strings.Join(ports, ",")
		}
		if hop := sbString(outbound, "hop_interval"); hop != "" {
			proxy["hop-interval"] = hop
		}
		sbApplyTLS(proxy, outbound, "sni")
		delete(proxy, "tls")
		return proxy, true

	case "tuic":
		proxy := sbBase(outbound, "tuic")
		proxy["uuid"] = sbString(outbound, "uuid")
		proxy["password"] = sbString(outbound, "password")
		if congestion := sbString(outbound, "congestion_control"); congestion != "" {
			proxy["congestion-controller"] = congestion
		}
		if relayMode := sbString(outbound, "udp_relay_mode"); relayMode != "" {
			proxy["udp-relay-mode"] = relayMode
		}
		if sbBool(outbound, "zero_rtt_handshake") {
			proxy["reduce-rtt"] = true
		}
		sbApplyTLS(proxy, outbound, "sni")
		delete(proxy, "tls")
		return proxy, true

	case "anytls":
		proxy := sbBase(outbound, "anytls")
		proxy["password"] = sbString(outbound, "password")
		sbApplyTLS(proxy, outbound, "sni")
		delete(proxy, "tls")
		return proxy, true

	case "socks":
		proxy := sbBase(outbound, "socks5")
		proxy["username"] = sbString(outbound, "username")
		proxy["password"] = sbString(outbound, "password")
		return proxy, true

	case "http":
		proxy := sbBase(outbound, "http")
		proxy["username"] = sbString(outbound, "username")
		proxy["password"] = sbString(outbound, "password")
		sbApplyTLS(proxy, outbound, "sni")
		return proxy, true

	case "wireguard":
		return convertSingBoxWireGuard(outbound)

	case "ssh":
		proxy := sbBase(outbound, "ssh")
		proxy["username"] = sbString(outbound, "user")
		proxy["password"] = sbString(outbound, "password")
		if key := sbString(outbound, "private_key"); key != "" {
			proxy["private-key"] = key
		}
		if passphrase := sbString(outbound, "private_key_passphrase"); passphrase != "" {
			proxy["private-key-passphrase"] = passphrase
		}
		return proxy, true
	}
	return nil, false
}

// convertSingBoxWireGuard handles the legacy outbound shape
// (server/peer_public_key/local_address on the outbound itself).
func convertSingBoxWireGuard(outbound map[string]any) (map[string]any, bool) {
	proxy := sbBase(outbound, "wireguard")
	proxy["private-key"] = sbString(outbound, "private_key")
	proxy["public-key"] = sbString(outbound, "peer_public_key")
	if psk := sbString(outbound, "pre_shared_key"); psk != "" {
		proxy["pre-shared-key"] = psk
	}
	applyWireGuardAddresses(proxy, sbStringList(outbound, "local_address"))
	if mtu, ok := sbInt(outbound, "mtu"); ok {
		proxy["mtu"] = mtu
	}
	if reserved := sbReserved(outbound); len(reserved) > 0 {
		proxy["reserved"] = reserved
	}
	return proxy, true
}

// convertSingBoxEndpoint handles the newer endpoints shape;
// only WireGuard endpoints become proxies.
func convertSingBoxEndpoint(endpoint map[string]any) (map[string]any, bool) {
	if sbString(endpoint, "type") != "wireguard" {
		return nil, false
	}
	proxy := map[string]any{
		"name":        sbString(endpoint, "tag"),
		"type":        "wireguard",
		"private-key": sbString(endpoint, "private_key"),
	}
	applyWireGuardAddresses(proxy, sbStringList(endpoint, "address"))
	if mtu, ok := sbInt(endpoint, "mtu"); ok {
		proxy["mtu"] = mtu
	}
	peers, _ := endpoint["peers"].([]any)
	if len(peers) == 0 {
		return nil, false
	}
	peer, _ := peers[0].(map[string]any)
	if peer == nil {
		return nil, false
	}
	proxy["server"] = sbString(peer, "address")
	if port, ok := sbInt(peer, "port"); ok {
		proxy["port"] = port
	}
	proxy["public-key"] = sbString(peer, "public_key")
	if psk := sbString(peer, "pre_shared_key"); psk != "" {
		proxy["pre-shared-key"] = psk
	}
	if allowed := sbStringList(peer, "allowed_ips"); len(allowed) > 0 {
		proxy["allowed-ips"] = sbAnyList(allowed)
	}
	if reserved := sbReserved(peer); len(reserved) > 0 {
		proxy["reserved"] = reserved
	}
	return proxy, true
}

func applyWireGuardAddresses(proxy map[string]any, addresses []string) {
	for _, address := range addresses {
		ip := strings.Split(address, "/")[0]
		if strings.Contains(ip, ":") {
			if _, taken := proxy["ipv6"]; !taken {
				proxy["ipv6"] = ip
			}
		} else if _, taken := proxy["ip"]; !taken {
			proxy["ip"] = ip
		}
	}
}

func sbReserved(m map[string]any) []any {
	raw, ok := m["reserved"].([]any)
	if !ok {
		return nil
	}
	reserved := make([]any, 0, len(raw))
	for _, item := range raw {
		switch value := item.(type) {
		case json.Number:
			if n, err := value.Int64(); err == nil {
				reserved = append(reserved, int(n))
			}
		case float64:
			reserved = append(reserved, int(value))
		}
	}
	return reserved
}

// parsePluginOpts parses a shadowsocks plugin_opts string
// ("obfs=http;obfs-host=example.com") into a mihomo plugin-opts
// map. Bare flags become true.
func parsePluginOpts(opts string) map[string]any {
	parsed := map[string]any{}
	for _, part := range strings.Split(opts, ";") {
		part = strings.TrimSpace(part)
		if part == "" {
			continue
		}
		key, value, found := strings.Cut(part, "=")
		key = strings.TrimSpace(key)
		if !found {
			parsed[key] = true
			continue
		}
		value = strings.TrimSpace(value)
		if key == "mux" {
			if mux, err := strconv.Atoi(value); err == nil {
				parsed[key] = mux
				continue
			}
		}
		parsed[key] = value
	}
	// mihomo's obfs plugin wants mode/host, sing-box passes
	// obfs/obfs-host through plugin_opts.
	if mode, ok := parsed["obfs"]; ok {
		if _, taken := parsed["mode"]; !taken {
			parsed["mode"] = mode
		}
		delete(parsed, "obfs")
	}
	if host, ok := parsed["obfs-host"]; ok {
		if _, taken := parsed["host"]; !taken {
			parsed["host"] = host
		}
		delete(parsed, "obfs-host")
	}
	return parsed
}

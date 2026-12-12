package com.tuxundl.android.core.util

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException

/**
 * Parses "host:port" (IPv6 as "[addr]:port", or a bare IPv6
 * address whose last colon separates the port).
 *
 * Invalid input fails loudly with [IllegalArgumentException]
 * instead of silently degrading: the old URL-based parse turned a
 * null host into loopback and let a missing port blow up inside
 * the [InetSocketAddress] constructor. IP literals are resolved
 * locally; a plain hostname is kept unresolved
 * ([InetSocketAddress.createUnresolved]) so parsing never triggers
 * a blocking DNS lookup or leaks the name to a resolver.
 *
 * Callers today feed this IP literals from the core
 * (querySocketUid) and from startHttp's listen address, both of
 * which stay on the resolved path.
 */
fun parseInetSocketAddress(address: String): InetSocketAddress {
    val trimmed = address.trim()

    val host: String
    val portText: String

    if (trimmed.startsWith("[")) {
        val close = trimmed.indexOf(']')

        require(close > 1 && close + 1 < trimmed.length && trimmed[close + 1] == ':') {
            "Invalid socket address: $address"
        }

        host = trimmed.substring(1, close)
        portText = trimmed.substring(close + 2)
    } else {
        val separator = trimmed.lastIndexOf(':')

        require(separator > 0) { "Invalid socket address: $address" }

        host = trimmed.substring(0, separator)
        portText = trimmed.substring(separator + 1)
    }

    require(host.isNotEmpty() && host.none { it.isWhitespace() || it == '_' || it == '/' }) {
        "Invalid host in socket address: $address"
    }

    val port = portText.toIntOrNull()

    require(port != null && port in 0..65535) {
        "Invalid port in socket address: $address"
    }

    return when {
        // IPv6 literal (contains a colon): getByName parses it
        // locally, it cannot be mistaken for a hostname.
        ':' in host -> InetSocketAddress(parseIpLiteral(host, address), port)

        // Dotted-quad candidate: validate the octets ourselves so
        // an invalid one (999.1.1.1) is rejected instead of being
        // handed to DNS as a hostname.
        host.all { it.isDigit() || it == '.' } ->
            InetSocketAddress(parseIpv4(host, address), port)

        // Hostname: never resolve here (blocking + DNS leak).
        host.all { it.isLetterOrDigit() || it == '-' || it == '.' } &&
            !host.startsWith(".") && !host.endsWith(".") && ".." !in host ->
            InetSocketAddress.createUnresolved(host, port)

        else -> throw IllegalArgumentException("Invalid host in socket address: $address")
    }
}

private fun parseIpv4(host: String, original: String): InetAddress {
    val octets = host.split(".")

    require(octets.size == 4 && octets.all { part ->
        part.isNotEmpty() && part.length <= 3 &&
            (part.length == 1 || !part.startsWith("0")) &&
            part.toIntOrNull()?.let { it in 0..255 } == true
    }) { "Invalid IPv4 address: $original" }

    return InetAddress.getByAddress(octets.map { it.toInt().toByte() }.toByteArray())
}

private fun parseIpLiteral(host: String, original: String): InetAddress {
    require(host.all { it.isLetterOrDigit() || it == ':' || it == '.' }) {
        "Invalid IP address: $original"
    }

    return try {
        InetAddress.getByName(host)
    } catch (e: UnknownHostException) {
        throw IllegalArgumentException("Invalid IP address: $original", e)
    }
}

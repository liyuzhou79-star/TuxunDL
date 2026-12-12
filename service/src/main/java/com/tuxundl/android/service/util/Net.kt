package com.tuxundl.android.service.util

import java.net.InetAddress
import java.net.UnknownHostException

data class IPNet(val ip: String, val prefix: Int)

/**
 * Parses and validates a CIDR literal ("10.0.0.0/8", "fe00::/9").
 * The address must be an IP literal of one family and the prefix
 * must fit that family (IPv4 0-32, IPv6 0-128); anything else
 * throws [IllegalArgumentException] here instead of surfacing
 * later inside VpnService.Builder.addRoute. Hostnames are never
 * resolved.
 */
fun parseCIDR(cidr: String): IPNet {
    val s = cidr.trim().split("/", limit = 2)

    if (s.size != 2)
        throw IllegalArgumentException("Invalid CIDR: $cidr")

    val address = s[0].trim()
    val prefix = s[1].trim().toIntOrNull()
        ?: throw IllegalArgumentException("Invalid CIDR prefix: $cidr")

    val maxPrefix = when {
        ':' in address -> {
            validateIpv6(address, cidr)
            128
        }
        address.all { it.isDigit() || it == '.' } -> {
            validateIpv4(address, cidr)
            32
        }
        else -> throw IllegalArgumentException("Invalid CIDR address: $cidr")
    }

    if (prefix !in 0..maxPrefix)
        throw IllegalArgumentException("CIDR prefix out of range: $cidr")

    return IPNet(address, prefix)
}

private fun validateIpv4(address: String, original: String) {
    val octets = address.split(".")

    if (octets.size != 4 || octets.any { part ->
            part.isEmpty() || part.length > 3 ||
                (part.length > 1 && part.startsWith("0")) ||
                part.toIntOrNull()?.let { it in 0..255 } != true
        })
        throw IllegalArgumentException("Invalid IPv4 CIDR address: $original")
}

private fun validateIpv6(address: String, original: String) {
    // A zone id ("%eth0") is meaningless for a route; reject it
    // along with any character an IPv6 literal cannot contain.
    // What remains contains a colon, so getByName parses it
    // locally and never falls back to DNS.
    if (address.any { !(it.isLetterOrDigit() || it == ':' || it == '.') })
        throw IllegalArgumentException("Invalid IPv6 CIDR address: $original")

    try {
        InetAddress.getByName(address)
    } catch (e: UnknownHostException) {
        throw IllegalArgumentException("Invalid IPv6 CIDR address: $original", e)
    }
}

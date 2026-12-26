package io.craftpanel.master.auth

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Resolves the real client IP for rate limiting without trusting arbitrary forwarding headers.
 *
 * `X-Forwarded-For` is only consulted when the direct TCP peer is itself inside one of the
 * configured trusted proxy CIDRs. In that case all header values are split on commas and walked
 * right-to-left: trusted proxy hops are skipped and the first valid, untrusted address is the
 * client (ignoring any client-supplied leading entries). When every valid hop is trusted, the
 * leftmost valid hop is returned. Malformed entries are never DNS-resolved and are ignored; if no
 * valid hop exists the normalized direct peer is returned.
 */
class ClientIpResolver(trustedCidrs: List<String>) {

    private val trustedNetworks: List<TrustedCidr> = parseTrustedCidrs(trustedCidrs)

    fun resolve(directPeer: String, xForwardedForHeaders: List<String>): String {
        val peerAddress = parseIpLiteral(directPeer) ?: return directPeer
        val normalizedPeer = normalize(peerAddress)

        if (trustedNetworks.isEmpty() || trustedNetworks.none { it.contains(peerAddress) }) {
            return normalizedPeer
        }

        val hops = xForwardedForHeaders
            .flatMap { it.split(',') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        var leftmostValid: InetAddress? = null
        for (entry in hops.asReversed()) {
            val address = parseIpLiteral(entry) ?: continue
            leftmostValid = address
            if (trustedNetworks.none { it.contains(address) }) {
                return normalize(address)
            }
        }

        return leftmostValid?.let(::normalize) ?: normalizedPeer
    }

    companion object {

        /** Parses the configured IP/CIDR entries, failing fast on any invalid entry. */
        fun parseTrustedCidrs(entries: List<String>): List<TrustedCidr> = entries.map { TrustedCidr.parse(it) }

        internal fun parseIpLiteral(raw: String): InetAddress? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.contains('%') || trimmed.contains('/')) return null
            if (trimmed.contains(':')) {
                return runCatching { InetAddress.ofLiteral(trimmed) }
                    .getOrNull()
                    ?.takeIf { it is Inet4Address || it is Inet6Address }
            }

            val parts = trimmed.split('.')
            if (parts.size != 4) return null
            val bytes = ByteArray(4)
            for ((index, part) in parts.withIndex()) {
                if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
                if (part.length > 1 && part[0] == '0') return null
                val value = part.toInt()
                if (value !in 0..255) return null
                bytes[index] = value.toByte()
            }
            return InetAddress.getByAddress(bytes)
        }

        private fun normalize(address: InetAddress): String = address.hostAddress
    }
}

/** One trusted proxy network parsed from an IP literal (bare IP = /32 or /128) or CIDR string. */
class TrustedCidr private constructor(private val network: ByteArray, val prefixLength: Int) {

    fun contains(address: InetAddress): Boolean {
        val bytes = address.address
        if (bytes.size != network.size) return false
        var remaining = prefixLength
        var index = 0
        while (remaining > 0) {
            val bitsInByte = minOf(remaining, 8)
            val mask = (0xFF shl (8 - bitsInByte)) and 0xFF
            if ((bytes[index].toInt() and mask) != (network[index].toInt() and mask)) return false
            remaining -= bitsInByte
            index++
        }
        return true
    }

    companion object {

        fun parse(raw: String): TrustedCidr {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                throw IllegalArgumentException("Invalid trusted proxy CIDR '$raw': entry must not be blank")
            }

            val slashIndex = trimmed.indexOf('/')
            if (slashIndex >= 0 && slashIndex != trimmed.lastIndexOf('/')) {
                throw IllegalArgumentException("Invalid trusted proxy CIDR '$raw': expected at most one '/'")
            }

            val ipPart = if (slashIndex >= 0) trimmed.substring(0, slashIndex) else trimmed
            val prefixPart = if (slashIndex >= 0) trimmed.substring(slashIndex + 1) else null
            val address = ClientIpResolver.parseIpLiteral(ipPart)
                ?: throw IllegalArgumentException("Invalid trusted proxy CIDR '$raw': '$ipPart' is not an IP address literal")
            val maxPrefix = address.address.size * 8

            val prefixLength = if (prefixPart == null) {
                maxPrefix
            } else {
                if (prefixPart.isEmpty() || !prefixPart.all { it in '0'..'9' }) {
                    throw IllegalArgumentException("Invalid trusted proxy CIDR '$raw': prefix length must be a number")
                }
                val parsed = prefixPart.toIntOrNull()
                    ?: throw IllegalArgumentException("Invalid trusted proxy CIDR '$raw': prefix length is out of range")
                if (parsed !in 0..maxPrefix) {
                    throw IllegalArgumentException("Invalid trusted proxy CIDR '$raw': prefix length must be between 0 and $maxPrefix")
                }
                parsed
            }

            return TrustedCidr(maskNetwork(address.address, prefixLength), prefixLength)
        }

        private fun maskNetwork(addressBytes: ByteArray, prefixLength: Int): ByteArray {
            val masked = addressBytes.copyOf()
            for (index in masked.indices) {
                val bitsBeforeByte = index * 8
                val bits = (prefixLength - bitsBeforeByte).coerceIn(0, 8)
                val mask = if (bits == 0) 0 else (0xFF shl (8 - bits)) and 0xFF
                masked[index] = (masked[index].toInt() and mask).toByte()
            }
            return masked
        }
    }
}

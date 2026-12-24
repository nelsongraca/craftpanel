package io.craftpanel.master.notifications.providers

import io.craftpanel.master.service.UnprocessableException
import java.net.URI
import java.net.URLEncoder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Shared validation/normalization/formatting helpers used by the provider adapters. */
object ChannelSupport {

    private const val MAX_TEXT = 3500

    /** Validates an absolute http(s) URL; self-hosted targets on a LAN are deliberately allowed. */
    fun validateUrl(raw: String): String {
        val value = raw.trim()
        if (value.isEmpty()) throw UnprocessableException("URL is required")
        if (value.length > 1024) throw UnprocessableException("URL must be at most 1024 characters")
        val uri = runCatching { URI(value) }.getOrNull() ?: throw UnprocessableException("Invalid URL")
        if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank()) {
            throw UnprocessableException("URL must be an absolute http(s) URL")
        }
        if (!uri.userInfo.isNullOrBlank()) {
            throw UnprocessableException("URL must not contain credentials; use the secret field instead")
        }
        return value
    }

    /** Discord/Slack webhook URLs carry the token, so only the origin is stored/returned in clear. */
    fun webhookOrigin(raw: String): String {
        val value = validateUrl(raw)
        val uri = URI(value)
        return "${uri.scheme}://${uri.host}"
    }

    fun requireSecret(value: String?, label: String): String {
        if (value.isNullOrBlank()) throw UnprocessableException("$label is required")
        return value.trim()
    }

    fun normalizeTopic(raw: String): String {
        val topic = raw.trim()
        if (topic.isEmpty()) throw UnprocessableException("ntfy topic is required")
        if (!topic.matches(Regex("[A-Za-z0-9_-]{1,64}"))) {
            throw UnprocessableException("ntfy topic may contain only letters, digits, '-' and '_' (max 64 characters)")
        }
        return topic
    }

    fun truncate(value: String): String = if (value.length <= MAX_TEXT) value else value.take(MAX_TEXT) + "…"

    fun encodeHeader(value: String): String = value.replace("\r", " ").replace("\n", " ")

    fun encodePath(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    fun hmacSha256Hex(secret: String, body: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        return mac.doFinal(body.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

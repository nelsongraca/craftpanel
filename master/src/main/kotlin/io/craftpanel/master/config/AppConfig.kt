package io.craftpanel.master.config

import io.craftpanel.master.auth.ClientIpResolver
import io.craftpanel.master.domain.ServerType
import io.ktor.server.config.*

data class DatabaseConfig(val url: String, val username: String, val password: String, val maximumPoolSize: Int)

data class JwtConfig(val secret: String, val issuer: String, val audience: String, val expirySeconds: Long)

data class GrpcConfig(
    val port: Int,
    val tlsCertPath: String,
    val tlsKeyPath: String,
    // Directory where auto-generated CA and server certs are persisted.
    // Ignored when tlsCertPath/tlsKeyPath are set explicitly.
    val certStorePath: String,
    val tlsSans: List<String>
) {

    // Explicit cert paths take priority over auto-gen
    val tlsEnabled: Boolean get() = tlsCertPath.isNotBlank() && tlsKeyPath.isNotBlank()
}

data class NodeConfig(val bootstrapToken: String)

data class DnsConfig(val provider: String, val cloudflareApiToken: String)

data class CorsOrigin(val host: String, val scheme: String)

data class CorsConfig(val origins: List<CorsOrigin>)

data class AuthConfig(val secureCookies: Boolean, val cookieDomain: String = "", val trustedProxyCidrs: List<String> = emptyList())

data class RateLimitConfig(val loginPerMinute: Int, val refreshPerMinute: Int, val totpVerifyPerMinute: Int = 10)

data class ImagesConfig(val minecraftImage: String, val proxyImage: String, val picolimboImage: String = "ghcr.io/quozul/picolimbo") {

    fun deriveImage(serverType: ServerType, tag: String): String {
        val base = when {
            serverType.isPicolimbo -> picolimboImage
            serverType.isProxy -> proxyImage
            else -> minecraftImage
        }
        return if (':' in base) base else "$base:$tag"
    }

    // Container working directory the persistent data volume binds to. itzg/minecraft-server
    // uses "/data"; the itzg/mc-proxy family (Velocity/BungeeCord/Waterfall) uses "/server".
    // PicoLimbo's WORKDIR is /usr/src/app — config (server.toml) lives there.
    fun dataContainerPath(serverType: ServerType): String = when {
        serverType.isPicolimbo -> "/usr/src/app"
        serverType.isProxy -> "/server"
        else -> "/data"
    }

    // Internal port the server process binds inside the container. itzg/minecraft-server
    // listens on 25565; the itzg/mc-proxy family (Velocity/BungeeCord/Waterfall) on 25577.
    // PicoLimbo listens on 25565 by default, same as game servers.
    fun internalListenPort(serverType: ServerType): Int = if (serverType.isProxy) 25577 else 25565
}

data class AdminSeedConfig(val email: String, val password: String, val username: String, val resetPassword: Boolean = false) {

    val enabled: Boolean get() = email.isNotBlank() && password.isNotBlank()
}

data class DockerConfig(val endpoint: String = "")

data class ForwardingConfig(val key: String)

data class UploadConfig(
    /** Hard cap for one batch transfer, including any time spent waiting for the agent. */
    val transferTimeoutMs: Long = 30 * 60 * 1000L,
    /** Abuse guard; the UI caps earlier. Files already streamed before the limit is hit are kept. */
    val maxFilesPerBatch: Int = 500
)

data class PushConfig(
    /** Optional explicit VAPID keys. When blank, a pair is generated and persisted in settings. */
    val vapidPublicKey: String = "",
    val vapidPrivateKey: String = "",
    /** VAPID `sub` claim — a mailto: or https: URI identifying the application operator. */
    val subject: String = "mailto:admin@craftpanel.local"
)

class AppConfig(config: ApplicationConfig) {

    val profile: String = config.propertyOrNull("app.profile")
        ?.getString() ?: "prod"

    val database = DatabaseConfig(
        url = config.property("database.url")
            .getString(),
        username = config.property("database.username")
            .getString(),
        password = secretFromFileOrValue(
            "DATABASE_PASSWORD",
            config.property("database.password")
                .getString()
        ),
        maximumPoolSize = config.property("database.maximumPoolSize")
            .getString()
            .toInt()
    )
    val jwt = JwtConfig(
        secret = secretFromFileOrValue(
            "JWT_SECRET",
            config.property("jwt.secret")
                .getString()
        ),
        issuer = config.property("jwt.issuer")
            .getString(),
        audience = config.property("jwt.audience")
            .getString(),
        expirySeconds = config.property("jwt.expirySeconds")
            .getString()
            .toLong()
    )
    val grpc = GrpcConfig(
        port = config.property("grpc.port")
            .getString()
            .toInt(),
        tlsCertPath = config.propertyOrNull("grpc.tlsCertPath")
            ?.getString() ?: "",
        tlsKeyPath = config.propertyOrNull("grpc.tlsKeyPath")
            ?.getString() ?: "",
        certStorePath = config.propertyOrNull("grpc.certStorePath")
            ?.getString() ?: "/etc/craftpanel/certs",
        tlsSans = config.propertyOrNull("grpc.tlsSans")
            ?.getString()
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() } ?: emptyList()
    )
    val node = NodeConfig(
        bootstrapToken = secretFromFileOrValue(
            "NODE_BOOTSTRAP_TOKEN",
            config.property("node.bootstrapToken")
                .getString()
        )
    )
    val cors = CorsConfig(
        origins = config.propertyOrNull("cors.publicUrls")
            ?.getString()
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.map { url ->
                val uri = java.net.URI(url)
                val host = requireNotNull(uri.host) { "PUBLIC_URLS entry '$url' must be a full URL, e.g. https://example.com" }
                val scheme = requireNotNull(uri.scheme) { "PUBLIC_URLS entry '$url' must include a scheme, e.g. https://example.com" }
                CorsOrigin(host = host, scheme = scheme)
            } ?: emptyList()
    )
    val auth = AuthConfig(
        secureCookies = config.propertyOrNull("auth.secureCookies")
            ?.getString()
            ?.toBooleanStrictOrNull() ?: true,
        cookieDomain = config.propertyOrNull("auth.cookieDomain")
            ?.getString() ?: "",
        trustedProxyCidrs = config.propertyOrNull("auth.trustedProxyCidrs")
            ?.getString()
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() } ?: emptyList()
    )
    val rateLimit = RateLimitConfig(
        loginPerMinute = config.propertyOrNull("rateLimit.loginPerMinute")
            ?.getString()
            ?.toIntOrNull() ?: 10,
        refreshPerMinute = config.propertyOrNull("rateLimit.refreshPerMinute")
            ?.getString()
            ?.toIntOrNull() ?: 30,
        totpVerifyPerMinute = config.propertyOrNull("rateLimit.totpVerifyPerMinute")
            ?.getString()
            ?.toIntOrNull() ?: 10
    )
    val upload = UploadConfig(
        transferTimeoutMs = config.propertyOrNull("upload.transferTimeoutMs")
            ?.getString()
            ?.toLongOrNull() ?: 30 * 60 * 1000L,
        maxFilesPerBatch = config.propertyOrNull("upload.maxFilesPerBatch")
            ?.getString()
            ?.toIntOrNull() ?: 500
    )
    val adminSeed = AdminSeedConfig(
        email = config.propertyOrNull("adminSeed.email")
            ?.getString() ?: "",
        password = config.propertyOrNull("adminSeed.password")
            ?.getString() ?: "",
        username = config.propertyOrNull("adminSeed.username")
            ?.getString() ?: "admin",
        resetPassword = config.propertyOrNull("adminSeed.resetPassword")
            ?.getString()
            ?.toBooleanStrictOrNull() ?: false
    )
    val docker = DockerConfig(
        endpoint = config.propertyOrNull("docker.endpoint")
            ?.getString() ?: ""
    )
    val push = PushConfig(
        vapidPublicKey = secretFromFileOrValue(
            "PUSH_VAPID_PUBLIC_KEY",
            config.propertyOrNull("push.vapidPublicKey")
                ?.getString() ?: ""
        ),
        vapidPrivateKey = secretFromFileOrValue(
            "PUSH_VAPID_PRIVATE_KEY",
            config.propertyOrNull("push.vapidPrivateKey")
                ?.getString() ?: ""
        ),
        subject = config.propertyOrNull("push.subject")
            ?.getString() ?: "mailto:admin@craftpanel.local"
    )
    val forwarding = ForwardingConfig(
        key = secretFromFileOrValue(
            "FORWARDING_KEY",
            config.propertyOrNull("forwarding.key")
                ?.getString() ?: ""
        )
    )

    init {
        // Fail fast on invalid trusted proxy configuration, even in dev profile.
        ClientIpResolver.parseTrustedCidrs(auth.trustedProxyCidrs)
    }

    fun validate() {
        if (profile == "dev") return
        val defaultJwtSecret = "changeme-at-least-32-characters-long"
        check(jwt.secret != defaultJwtSecret && jwt.secret.length >= 32) {
            "JWT_SECRET must be set to a non-default value of at least 32 characters"
        }
        check(node.bootstrapToken != "changeme" && node.bootstrapToken.length >= 16) {
            "NODE_BOOTSTRAP_TOKEN must be set to a non-default value of at least 16 characters"
        }
        check(cors.origins.isNotEmpty()) {
            "PUBLIC_URLS must be set outside app.profile=dev, or the API will reject every browser request with CORS 403"
        }
        val defaultForwardingKey = "Y2hhbmdlbWUtMzItYnl0ZXMtZGV2LWtleS1vbmx5ISE="
        check(forwarding.key != defaultForwardingKey) {
            "FORWARDING_KEY must be set to a non-default value"
        }
        check(
            runCatching {
                java.util.Base64.getDecoder()
                    .decode(forwarding.key)
            }.getOrNull()?.size == 32
        ) {
            "FORWARDING_KEY must be set to Base64 of 32 raw bytes (AES-256 key)"
        }
        // TLS is always enforced: either via explicit cert paths or auto-generated certs.
        // The actual TLS enforcement happens in GrpcServer.start().
    }
}

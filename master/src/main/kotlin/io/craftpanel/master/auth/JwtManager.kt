package io.craftpanel.master.auth

import com.auth0.jwt.JWT
import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.algorithms.Algorithm
import io.craftpanel.master.config.JwtConfig
import java.time.Instant
import kotlin.uuid.Uuid

const val JWT_AUTH = "auth-jwt"

data class TokenClaims(val userId: Uuid, val name: String, val email: String, val groups: List<String>, val sessionFamilyId: Uuid? = null)

class JwtManager(private val config: JwtConfig) {

    val expirySeconds: Long get() = config.expirySeconds

    private val algorithm = Algorithm.HMAC256(config.secret)

    val verifier: JWTVerifier = JWT.require(algorithm)
        .withIssuer(config.issuer)
        .withAudience(config.audience)
        .withClaimPresence("sub")
        .withClaim(TOKEN_TYPE_CLAIM, ACCESS_TOKEN_TYPE)
        .build()

    val tempVerifier: JWTVerifier = JWT.require(algorithm)
        .withIssuer(config.issuer)
        .withAudience(config.audience)
        .withClaimPresence("sub")
        .withClaim(TOKEN_TYPE_CLAIM, TOTP_CHALLENGE_TOKEN_TYPE)
        .withClaim("totp_challenge", true)
        .build()

    fun generate(claims: TokenClaims): String {
        val now = Instant.now()
        return JWT.create()
            .withIssuer(config.issuer)
            .withAudience(config.audience)
            .withSubject(claims.userId.toString())
            .withClaim(TOKEN_TYPE_CLAIM, ACCESS_TOKEN_TYPE)
            .withClaim("name", claims.name)
            .withClaim("email", claims.email)
            .withClaim("groups", claims.groups)
            .apply {
                claims.sessionFamilyId?.let { withClaim("sid", it.toString()) }
            }
            .withIssuedAt(now)
            .withExpiresAt(now.plusSeconds(config.expirySeconds))
            .sign(algorithm)
    }

    // Short-lived single-purpose token that proves the password step of a login
    // but has no access rights. Verified against tempVerifier, never the access verifier.
    fun generateTotpTempToken(userId: Uuid): String {
        val now = Instant.now()
        return JWT.create()
            .withIssuer(config.issuer)
            .withAudience(config.audience)
            .withSubject(userId.toString())
            .withClaim(TOKEN_TYPE_CLAIM, TOTP_CHALLENGE_TOKEN_TYPE)
            .withClaim("totp_challenge", true)
            .withIssuedAt(now)
            .withExpiresAt(now.plusSeconds(TEMP_TOKEN_TTL_SECONDS))
            .sign(algorithm)
    }

    companion object {
        const val TEMP_TOKEN_TTL_SECONDS = 60L
        const val TOKEN_TYPE_CLAIM = "token_type"
        const val ACCESS_TOKEN_TYPE = "access"
        const val TOTP_CHALLENGE_TOKEN_TYPE = "totp_challenge"
    }
}

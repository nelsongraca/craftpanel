package io.craftpanel.master.auth

import com.auth0.jwt.JWT
import com.auth0.jwt.exceptions.JWTVerificationException
import io.craftpanel.master.config.JwtConfig
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.uuid.Uuid

class JwtManagerTest :
    FunSpec({
        val jwtManager = JwtManager(
            JwtConfig(
                secret = "test-secret-that-is-at-least-32-characters!!",
                issuer = "craftpanel-test",
                audience = "craftpanel-test",
                expirySeconds = 900
            )
        )
        val claims = TokenClaims(
            userId = Uuid.random(),
            name = "Alice",
            email = "alice@example.com",
            groups = listOf("Viewer")
        )

        test("access token verifies with the access verifier but not the temp verifier") {
            val token = jwtManager.generate(claims)

            JWT.decode(token).getClaim("token_type")
                .asString() shouldBe "access"
            jwtManager.verifier.verify(token).subject shouldBe claims.userId.toString()
            shouldThrow<JWTVerificationException> {
                jwtManager.tempVerifier.verify(token)
            }
        }

        test("temp token verifies with the temp verifier but not the access verifier") {
            val token = jwtManager.generateTotpTempToken(claims.userId)

            JWT.decode(token).getClaim("token_type")
                .asString() shouldBe "totp_challenge"
            JWT.decode(token).getClaim("totp_challenge")
                .asBoolean() shouldBe true
            jwtManager.tempVerifier.verify(token).subject shouldBe claims.userId.toString()
            shouldThrow<JWTVerificationException> {
                jwtManager.verifier.verify(token)
            }
        }
    })

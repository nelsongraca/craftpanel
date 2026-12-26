package io.craftpanel.master.auth

import io.craftpanel.master.database.schema.RefreshTokens
import io.craftpanel.master.database.schema.Users
import io.craftpanel.master.service.repo.UserRepository
import io.craftpanel.master.util.CryptoUtils
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

data class RefreshTokenResult(val rawToken: String, val expiresAt: LocalDateTime, val familyId: Uuid)

class RefreshTokenService(private val userRepository: UserRepository, private val now: () -> Instant = Clock.System::now) {

    private val tokenLifetime = 30.days

    /** Reuse of a just-rotated token within this window is treated as a concurrent tab refresh. */
    private val reuseGracePeriod = 30.seconds

    /** Lifetime of every refresh token, in seconds — used as the refresh cookie's Max-Age. */
    val cookieMaxAgeSeconds: Long = tokenLifetime.inWholeSeconds

    fun issue(userId: Uuid): RefreshTokenResult {
        val rawToken = generateRaw()
        val hash = sha256Hex(rawToken)
        val familyId = Uuid.random()
        val expiresAt = now()
            .plus(tokenLifetime)

        transaction {
            RefreshTokens.insert {
                it[RefreshTokens.userId] = EntityID(userId, Users)
                it[RefreshTokens.tokenHash] = hash
                it[RefreshTokens.familyId] = familyId
                it[RefreshTokens.expiresAt] = expiresAt.toLocalDateTime(TimeZone.UTC)
                it[RefreshTokens.revoked] = false
                it[RefreshTokens.revokedAt] = null
            }
        }

        return RefreshTokenResult(rawToken, expiresAt.toLocalDateTime(TimeZone.UTC), familyId)
    }

    fun rotate(rawToken: String): Pair<Uuid, RefreshTokenResult>? {
        val hash = sha256Hex(rawToken)
        val now = now()
        val nowLocal = now.toLocalDateTime(TimeZone.UTC)

        return transaction {
            val row = RefreshTokens.selectAll()
                .where { RefreshTokens.tokenHash eq hash }
                .firstOrNull()
                ?: return@transaction null

            val userId = row[RefreshTokens.userId].value
            val familyId = row[RefreshTokens.familyId]

            if (row[RefreshTokens.revoked]) {
                val revokedAt = row[RefreshTokens.revokedAt]
                if (revokedAt != null) {
                    val sinceRevoked = now - revokedAt.toInstant(TimeZone.UTC)
                    if (sinceRevoked <= reuseGracePeriod) {
                        // Concurrent tab refreshing with the same cookie: reject this request only.
                        return@transaction null
                    }
                }
                revokeFamily(userId, familyId, nowLocal)
                return@transaction null
            }

            if (row[RefreshTokens.expiresAt].toInstant(TimeZone.UTC) <= now) return@transaction null

            if (!userRepository.isActive(userId)) return@transaction null

            val newFamilyId = familyId ?: Uuid.random()
            val updated = RefreshTokens.update({
                (RefreshTokens.id eq row[RefreshTokens.id]) and (RefreshTokens.revoked eq false)
            }) {
                it[RefreshTokens.revoked] = true
                it[RefreshTokens.revokedAt] = nowLocal
                if (familyId == null) it[RefreshTokens.familyId] = newFamilyId
            }
            if (updated != 1) return@transaction null

            val rawNewToken = generateRaw()
            val newHash = sha256Hex(rawNewToken)
            val newExpiresAt = now.plus(tokenLifetime)

            RefreshTokens.insert {
                it[RefreshTokens.userId] = EntityID(userId, Users)
                it[RefreshTokens.tokenHash] = newHash
                it[RefreshTokens.familyId] = newFamilyId
                it[RefreshTokens.expiresAt] = newExpiresAt.toLocalDateTime(TimeZone.UTC)
                it[RefreshTokens.revoked] = false
                it[RefreshTokens.revokedAt] = null
            }

            userId to RefreshTokenResult(rawNewToken, newExpiresAt.toLocalDateTime(TimeZone.UTC), newFamilyId)
        }
    }

    fun revoke(rawToken: String) {
        val hash = sha256Hex(rawToken)
        val revokedAt = now().toLocalDateTime(TimeZone.UTC)
        transaction {
            RefreshTokens.update({
                (RefreshTokens.tokenHash eq hash) and (RefreshTokens.revoked eq false)
            }) {
                it[RefreshTokens.revoked] = true
                it[RefreshTokens.revokedAt] = revokedAt
            }
        }
    }

    fun revokeAll(userId: Uuid) {
        val revokedAt = now().toLocalDateTime(TimeZone.UTC)
        transaction {
            RefreshTokens.update({
                (RefreshTokens.userId eq userId) and (RefreshTokens.revoked eq false)
            }) {
                it[RefreshTokens.revoked] = true
                it[RefreshTokens.revokedAt] = revokedAt
            }
        }
    }

    fun revokeAllExceptCurrent(userId: Uuid, currentRawToken: String) {
        val currentHash = sha256Hex(currentRawToken)
        val revokedAt = now().toLocalDateTime(TimeZone.UTC)
        transaction {
            RefreshTokens.update({
                (RefreshTokens.userId eq userId) and
                    (RefreshTokens.tokenHash neq currentHash) and
                    (RefreshTokens.revoked eq false)
            }) {
                it[RefreshTokens.revoked] = true
                it[RefreshTokens.revokedAt] = revokedAt
            }
        }
    }

    /** Revokes every active session of [userId] except tokens belonging to [familyId]. */
    fun revokeAllExceptFamily(userId: Uuid, familyId: Uuid) {
        val revokedAt = now().toLocalDateTime(TimeZone.UTC)
        transaction {
            RefreshTokens.update({
                (RefreshTokens.userId eq userId) and
                    (RefreshTokens.revoked eq false) and
                    (RefreshTokens.familyId.isNull() or (RefreshTokens.familyId neq familyId))
            }) {
                it[RefreshTokens.revoked] = true
                it[RefreshTokens.revokedAt] = revokedAt
            }
        }
    }

    private fun revokeFamily(userId: Uuid, familyId: Uuid?, revokedAt: LocalDateTime) {
        val condition = if (familyId != null) {
            (RefreshTokens.familyId eq familyId) and (RefreshTokens.revoked eq false)
        } else {
            // Legacy rows predating token families: fall back to revoking all of the user's active tokens.
            (RefreshTokens.userId eq userId) and (RefreshTokens.revoked eq false)
        }
        RefreshTokens.update({ condition }) {
            it[RefreshTokens.revoked] = true
            it[RefreshTokens.revokedAt] = revokedAt
        }
    }

    private fun generateRaw(): String = CryptoUtils.generateToken(48)

    private fun sha256Hex(input: String): String = HexFormat.of()
        .formatHex(
            MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray())
        )
}

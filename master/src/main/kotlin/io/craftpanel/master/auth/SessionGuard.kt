package io.craftpanel.master.auth

import io.craftpanel.master.service.UnauthorizedException
import io.craftpanel.master.service.repo.UserRepository
import kotlin.uuid.Uuid

/** The result of validating an authenticated request against the current user and session state. */
data class SessionUser(val userId: Uuid, val mustChangePassword: Boolean)

/**
 * Central authentication gate behind [authUserId]: rejects missing/inactive users and sessions whose
 * refresh-token family has been revoked (logout, logout-all, password change/reset, deactivation).
 */
class SessionGuard(private val userRepository: UserRepository) {

    fun requireSession(userId: Uuid, sessionFamilyId: Uuid?): SessionUser {
        val user = userRepository.findById(userId)
            ?: throw UnauthorizedException("Invalid session")
        if (!user.isActive) throw UnauthorizedException("Invalid session")
        if (sessionFamilyId != null && !userRepository.hasActiveRefreshTokenFamily(sessionFamilyId)) {
            throw UnauthorizedException("Invalid session")
        }
        return SessionUser(userId = user.id, mustChangePassword = user.mustChangePassword)
    }
}

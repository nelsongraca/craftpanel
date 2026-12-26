package io.craftpanel.master.auth

import io.craftpanel.master.service.UnprocessableException

/** Shared password strength rules for account creation, admin resets, and password changes. */
object PasswordPolicy {

    const val MIN_LENGTH = 12
    const val MAX_LENGTH = 256

    fun validate(password: String) {
        if (password.isBlank()) throw UnprocessableException("Password must not be blank")
        if (password.length < MIN_LENGTH) throw UnprocessableException("Password must be at least $MIN_LENGTH characters")
        if (password.length > MAX_LENGTH) throw UnprocessableException("Password must be at most $MAX_LENGTH characters")
    }

    fun validateChange(newPassword: String, currentHash: String) {
        validate(newPassword)
        if (Argon2Hasher.verify(newPassword, currentHash)) {
            throw UnprocessableException("New password must be different from the current password")
        }
    }
}

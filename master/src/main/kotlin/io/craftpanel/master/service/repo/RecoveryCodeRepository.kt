package io.craftpanel.master.service.repo

import kotlin.uuid.Uuid

interface RecoveryCodeRepository {

    fun insert(userId: Uuid, codeHashes: List<String>)

    /**
     * Atomically marks the first matching unused code as used. Returns true only when exactly
     * one row was updateable, so concurrent callers can never both consume the same code.
     */
    fun consumeCode(userId: Uuid, codeHashes: List<String>): Boolean

    fun countRemaining(userId: Uuid): Int

    fun deleteAll(userId: Uuid)
}

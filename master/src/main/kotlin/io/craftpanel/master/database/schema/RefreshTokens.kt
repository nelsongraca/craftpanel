package io.craftpanel.master.database.schema

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.CurrentDateTime
import org.jetbrains.exposed.v1.datetime.datetime

object RefreshTokens : Table("refresh_tokens") {

    val id = uuid("id").autoGenerate()
    val userId = reference("user_id", Users, onDelete = ReferenceOption.CASCADE)
    val tokenHash = varchar("token_hash", 64)
    val familyId = uuid("family_id").nullable()
    val expiresAt = datetime("expires_at")
    val revoked = bool("revoked").default(false)
    val revokedAt = datetime("revoked_at").nullable()
    val createdAt = datetime("created_at").defaultExpression(CurrentDateTime)

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, tokenHash)
        index(false, userId)
        index(false, familyId)
    }
}

package io.craftpanel.master.service

import io.craftpanel.master.auth.AccessResolver
import io.craftpanel.master.auth.Argon2Hasher
import io.craftpanel.master.auth.PasswordPolicy
import io.craftpanel.master.auth.RefreshTokenService
import io.craftpanel.master.auth.TrustedDeviceService
import io.craftpanel.master.auth.WsTicketService
import io.craftpanel.master.database.entity.User
import io.craftpanel.master.database.schema.UserGroupAssignments
import io.craftpanel.master.database.schema.Users
import io.craftpanel.master.service.repo.UserRepository
import io.craftpanel.master.service.repo.UserRow
import io.craftpanel.master.util.toUtcString
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

@Serializable
data class CreateUserRequest(val username: String, val email: String, val password: String, @SerialName("force_password_change") val forcePasswordChange: Boolean? = false)

@Serializable
data class PatchUserRequest(val username: String? = null, val email: String? = null, @SerialName("is_active") val isActive: Boolean? = null)

@Serializable
data class ResetPasswordRequest(val password: String, @SerialName("force_password_change") val forcePasswordChange: Boolean? = true)

@Serializable
data class UserResponse(
    val id: String,
    val username: String,
    val email: String,
    @SerialName("is_active") val isActive: Boolean,
    @SerialName("created_at") val createdAt: String,
    @SerialName("must_change_password") val mustChangePassword: Boolean = false,
    val groups: List<String> = emptyList(),
    @SerialName("last_login_at") val lastLoginAt: String? = null
)

@Serializable
data class UsersListResponse(val users: List<UserResponse>)

class UserService(
    private val userRepository: UserRepository,
    private val accessResolver: AccessResolver,
    private val refreshTokenService: RefreshTokenService,
    private val trustedDeviceService: TrustedDeviceService,
    private val wsTicketService: WsTicketService
) {

    fun listUsers(): UsersListResponse = UsersListResponse(
        userRepository.listAll()
            .map { it.toResponse(userRepository) }
    )

    fun createUser(req: CreateUserRequest): UserResponse {
        PasswordPolicy.validate(req.password)
        val hash = Argon2Hasher.hash(req.password)
        val byUsername = userRepository.findByUsername(req.username)
        val byEmail = userRepository.findByEmail(req.email)
        if (byUsername != null || byEmail != null) throw ConflictException("Username or email already taken")
        return transaction {
            val e = User.new {
                this.username = req.username
                this.email = req.email
                this.passwordHash = hash
                this.mustChangePassword = req.forcePasswordChange ?: false
            }
            val row = Users.selectAll()
                .where { Users.id eq e.id }
                .first()
            UserRow(
                id = row[Users.id].value,
                username = row[Users.username],
                email = row[Users.email],
                isActive = row[Users.isActive],
                createdAt = row[Users.createdAt].toUtcString(),
                mustChangePassword = row[Users.mustChangePassword]
            )
        }.toResponse(userRepository)
    }

    fun getUser(targetId: Uuid): UserResponse = userRepository.findById(targetId)
        ?.toResponse(userRepository) ?: throw NotFoundException("User not found")

    fun updateUser(targetId: Uuid, req: PatchUserRequest): UserResponse {
        userRepository.findById(targetId) ?: throw NotFoundException("User not found")
        if (req.username != null || req.email != null) {
            val byUsername = if (req.username != null) userRepository.findByUsername(req.username) else null
            val byEmail = if (req.email != null) userRepository.findByEmail(req.email) else null
            val conflict = listOfNotNull(byUsername, byEmail).any { it.id != targetId }
            if (conflict) throw UnprocessableException("Username or email already taken")
        }
        transaction {
            User.findById(targetId)
                ?.let {
                    if (req.username != null) it.username = req.username
                    if (req.email != null) it.email = req.email
                    if (req.isActive != null) it.isActive = req.isActive
                }
        }
        if (req.isActive == false) {
            refreshTokenService.revokeAll(targetId)
            trustedDeviceService.revokeAll(targetId)
            wsTicketService.revokeForUser(targetId)
        }
        accessResolver.invalidate(targetId)
        return userRepository.findById(targetId)!!
            .toResponse(userRepository)
    }

    fun deleteUser(targetId: Uuid) {
        userRepository.findById(targetId) ?: throw NotFoundException("User not found")
        // Child rows (assignments, refresh tokens, recovery codes, trusted devices) cascade from Users.
        transaction {
            User.findById(targetId)
                ?.delete()
        }
        wsTicketService.revokeForUser(targetId)
        accessResolver.invalidate(targetId)
    }

    fun resetPassword(targetId: Uuid, req: ResetPasswordRequest) {
        userRepository.findById(targetId) ?: throw NotFoundException("User not found")
        PasswordPolicy.validate(req.password)
        val hash = Argon2Hasher.hash(req.password)
        userRepository.updatePassword(targetId, hash)
        userRepository.setMustChangePassword(targetId, req.forcePasswordChange ?: true)
        refreshTokenService.revokeAll(targetId)
        trustedDeviceService.revokeAll(targetId)
        wsTicketService.revokeForUser(targetId)
    }
}

private fun UserRow.toResponse(repo: UserRepository) = UserResponse(
    id = id.toString(),
    username = username,
    email = email,
    isActive = isActive,
    createdAt = createdAt,
    mustChangePassword = mustChangePassword,
    groups = repo.getUserGroups(id)
        .map { it.groupName },
    lastLoginAt = lastLoginAt
)

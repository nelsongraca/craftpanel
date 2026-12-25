package io.craftpanel.master.auth

import io.craftpanel.master.service.repo.GroupRepository
import io.craftpanel.master.service.repo.UserRepository
import kotlin.uuid.Uuid

/**
 * Builds a user's [GrantIndex] from their active group assignments and each group's permission
 * nodes. Returns null when the user is inactive or has no assignments. This is the one DB/repo
 * loading adapter shared by [GrantIndexAccessResolver] and the visibility resolvers.
 */
internal fun loadGrantIndex(userRepository: UserRepository, groupRepository: GroupRepository, userId: Uuid): GrantIndex? {
    if (!userRepository.isActive(userId)) return null
    val assignments = userRepository.listAssignments(userId)
    if (assignments.isEmpty()) return null
    val permissionsByGroup = assignments.map { it.groupId }
        .toSet()
        .associateWith { groupRepository.getPermissions(it).toSet() }
    return GrantIndex.from(
        assignments.map { AssignmentScope(it.groupId, it.scopeType, it.scopeId) },
        permissionsByGroup
    )
}

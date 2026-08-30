package org.julsz.smnt.auth

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.response.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.julsz.smnt.db.UserHotelRoles
import org.julsz.smnt.db.Users

/**
 * Validates credentials against the users table. An account whose `password_hash` is
 * null/blank cannot be used — an admin must set a password first (`POST /api/users`
 * always sets one; legacy hashless rows need `PUT /api/users/{id}/password` or the
 * `RESERVEO_ADMIN_*` startup bootstrap). There is no self-signup flow.
 */
fun authenticateUser(email: String, password: String): AuthPrincipal? = transaction {
    val row = Users.selectAll().where { Users.email eq email }.firstOrNull() ?: return@transaction null
    val storedHash = row[Users.passwordHash]
    if (storedHash.isNullOrBlank()) return@transaction null
    if (!PasswordHasher.verify(password, storedHash)) return@transaction null
    AuthPrincipal(
        userId  = row[Users.id],
        name    = row[Users.name],
        email   = row[Users.email],
        appRole = row[Users.appRole]
    )
}

/** Returns false (and responds 401/403) unless the current principal is an admin. */
suspend fun ApplicationCall.requireAdmin(): Boolean {
    val principal = principal<AuthPrincipal>()
        ?: run { respond(HttpStatusCode.Unauthorized); return false }
    if (principal.appRole != "admin") {
        respond(HttpStatusCode.Forbidden, "Admin role required")
        return false
    }
    return true
}

private fun hotelRoleFor(userId: Int, hotelId: Int): String? = transaction {
    UserHotelRoles.selectAll()
        .where { (UserHotelRoles.userId eq userId) and (UserHotelRoles.hotelId eq hotelId) }
        .firstOrNull()?.get(UserHotelRoles.role)
}

/**
 * Returns false (and responds 401/403) unless the current principal holds one of [allowed] roles
 * for [hotelId]. A global `app_role = admin` user is always allowed, regardless of hotel role.
 */
suspend fun ApplicationCall.requireHotelRole(hotelId: Int, allowed: Set<String>): Boolean {
    val principal = principal<AuthPrincipal>()
        ?: run { respond(HttpStatusCode.Unauthorized); return false }
    if (principal.appRole == "admin") return true
    val role = hotelRoleFor(principal.userId, hotelId)
    if (role == null || role !in allowed) {
        respond(HttpStatusCode.Forbidden, "Insufficient role for this hotel")
        return false
    }
    return true
}

/** Hotel-scoped admin: full control (config + reservations) within that hotel. */
suspend fun ApplicationCall.requireHotelAdmin(hotelId: Int): Boolean =
    requireHotelRole(hotelId, setOf("admin"))

/** Hotel-scoped manager or admin: reservation-workflow endpoints, excludes config endpoints. */
suspend fun ApplicationCall.requireHotelManager(hotelId: Int): Boolean =
    requireHotelRole(hotelId, setOf("admin", "manager"))

/**
 * Hotel-scoped read access: any explicit role in the hotel (admin/manager/viewer), or a
 * global `app_role = admin`. Use on GET endpoints so a valid login with no role in the
 * hotel can't read its data.
 */
suspend fun ApplicationCall.requireHotelMember(hotelId: Int): Boolean =
    requireHotelRole(hotelId, setOf("admin", "manager", "viewer"))

/** All hotel ids the user holds any role in — scopes cross-hotel list endpoints. */
fun hotelIdsFor(userId: Int): List<Int> = transaction {
    UserHotelRoles.selectAll()
        .where { UserHotelRoles.userId eq userId }
        .map { it[UserHotelRoles.hotelId] }
}

/**
 * Read guard for list endpoints taking an optional `?hotelId=`. With a hotelId, the caller
 * must hold a role in that hotel (global admin always passes). Without one, the listing is
 * unscoped and only a global admin may read it. Responds 401/403 itself; returns false when
 * the caller may not proceed.
 */
suspend fun ApplicationCall.requireReadScope(hotelId: Int?): Boolean =
    if (hotelId != null) requireHotelMember(hotelId) else requireAdmin()

/**
 * For cross-hotel *read* endpoints (e.g. the shared guest list): requires any explicit hotel
 * role — viewer included — or a global admin. Blocks accounts with no hotel access at all.
 */
suspend fun ApplicationCall.requireAnyHotelRole(): Boolean {
    val principal = principal<AuthPrincipal>()
        ?: run { respond(HttpStatusCode.Unauthorized); return false }
    if (principal.appRole == "admin") return true
    val hasRole = transaction {
        UserHotelRoles.selectAll()
            .where { UserHotelRoles.userId eq principal.userId }
            .count() > 0
    }
    if (!hasRole) {
        respond(HttpStatusCode.Forbidden, "No hotel access")
        return false
    }
    return true
}

/**
 * For endpoints not scoped to a single hotel (e.g. guests, which are shared across hotels):
 * requires manager or admin role in at least one hotel. Viewers are blocked.
 */
suspend fun ApplicationCall.requireAnyManagerRole(): Boolean {
    val principal = principal<AuthPrincipal>()
        ?: run { respond(HttpStatusCode.Unauthorized); return false }
    if (principal.appRole == "admin") return true
    val hasRole = transaction {
        UserHotelRoles.selectAll()
            .where { (UserHotelRoles.userId eq principal.userId) and (UserHotelRoles.role inList listOf("admin", "manager")) }
            .count() > 0
    }
    if (!hasRole) {
        respond(HttpStatusCode.Forbidden, "Manager or admin role required")
        return false
    }
    return true
}

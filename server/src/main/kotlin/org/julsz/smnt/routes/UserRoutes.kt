package org.julsz.smnt.routes

import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import org.jetbrains.exposed.sql.JoinType
import org.julsz.smnt.ChangePasswordRequest
import org.julsz.smnt.CreateUserRequest
import org.julsz.smnt.LoginRequest
import org.julsz.smnt.SetPasswordRequest
import org.julsz.smnt.UserDto
import org.julsz.smnt.UserHotelRoleDto
import org.julsz.smnt.auth.AuthPrincipal
import org.julsz.smnt.auth.LoginRateLimiter
import org.julsz.smnt.auth.PasswordHasher
import org.julsz.smnt.auth.PasswordPolicy
import org.julsz.smnt.auth.authenticateUser
import org.julsz.smnt.auth.requireAdmin
import org.julsz.smnt.db.Hotels
import org.julsz.smnt.db.UserHotelRoles
import org.julsz.smnt.db.Users
import java.time.format.DateTimeFormatter

private val dtFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/**
 * Unauthenticated. The only pre-login endpoint: verifies email + password and returns the
 * matching [UserDto]. Replaces the old public user-list + `/users/me` probe.
 */
fun Route.authRoutes() {
    post("/auth/login") {
        val req = call.receive<LoginRequest>()
        val key = "${req.email.lowercase()}|${call.request.origin.remoteHost}"
        if (!LoginRateLimiter.allow(key)) {
            return@post call.respond(HttpStatusCode.TooManyRequests, "Too many login attempts — wait a minute")
        }
        val principal = authenticateUser(req.email, req.password)
            ?: return@post call.respond(HttpStatusCode.Unauthorized)
        val user = queryUsers().firstOrNull { it.id == principal.userId }
            ?: return@post call.respond(HttpStatusCode.Unauthorized)
        call.respond(user)
    }
}

fun Route.userRoutes() {
    // Admin-only: powers the DB-viewer user table. No password hashes in the DTO.
    get("/users") {
        if (!call.requireAdmin()) return@get
        call.respond(queryUsers())
    }

    get("/users/me") {
        val principal = call.principal<AuthPrincipal>()
            ?: return@get call.respond(HttpStatusCode.Unauthorized)
        val user = queryUsers().firstOrNull { it.id == principal.userId }
            ?: return@get call.respond(HttpStatusCode.NotFound)
        call.respond(user)
    }

    get("/users/{id}/hotels") {
        val userId = call.parameters["id"]?.toIntOrNull()
            ?: return@get call.respond(HttpStatusCode.BadRequest, "Invalid user id")
        val principal = call.principal<AuthPrincipal>()
            ?: return@get call.respond(HttpStatusCode.Unauthorized)
        // A user may read their own role map; anyone else's requires admin.
        if (userId != principal.userId && !call.requireAdmin()) return@get
        call.respond(queryUserHotels(userId))
    }

    post("/users") {
        if (!call.requireAdmin()) return@post
        val req = call.receive<CreateUserRequest>()
        PasswordPolicy.validate(req.password)?.let {
            return@post call.respond(HttpStatusCode.BadRequest, it)
        }
        call.respond(HttpStatusCode.Created, createUser(req))
    }

    // Admin-issued reset — no knowledge of the old password required.
    put("/users/{id}/password") {
        if (!call.requireAdmin()) return@put
        val userId = call.parameters["id"]?.toIntOrNull()
            ?: return@put call.respond(HttpStatusCode.BadRequest, "Invalid user id")
        val req = call.receive<SetPasswordRequest>()
        PasswordPolicy.validate(req.password)?.let {
            return@put call.respond(HttpStatusCode.BadRequest, it)
        }
        val updated = transaction {
            Users.update({ Users.id eq userId }) { it[passwordHash] = PasswordHasher.hash(req.password) }
        }
        if (updated == 0) call.respond(HttpStatusCode.NotFound)
        else call.respond(HttpStatusCode.NoContent)
    }

    // Self-service change — must prove the current password.
    put("/users/me/password") {
        val principal = call.principal<AuthPrincipal>()
            ?: return@put call.respond(HttpStatusCode.Unauthorized)
        val req = call.receive<ChangePasswordRequest>()
        if (authenticateUser(principal.email, req.currentPassword) == null) {
            return@put call.respond(HttpStatusCode.Unauthorized, "Current password is incorrect")
        }
        PasswordPolicy.validate(req.newPassword)?.let {
            return@put call.respond(HttpStatusCode.BadRequest, it)
        }
        transaction {
            Users.update({ Users.id eq principal.userId }) { it[passwordHash] = PasswordHasher.hash(req.newPassword) }
        }
        call.respond(HttpStatusCode.NoContent)
    }
}

private fun queryUsers(): List<UserDto> = transaction {
    Users.selectAll().orderBy(Users.id, SortOrder.ASC).map {
        UserDto(
            id        = it[Users.id],
            name      = it[Users.name],
            email     = it[Users.email],
            appRole   = it[Users.appRole],
            createdAt = it[Users.createdAt].format(dtFormatter)
        )
    }
}

private fun queryUserHotels(userId: Int): List<UserHotelRoleDto> = transaction {
    UserHotelRoles
        .join(Hotels, JoinType.INNER, onColumn = UserHotelRoles.hotelId, otherColumn = Hotels.id)
        .selectAll()
        .where { UserHotelRoles.userId eq userId }
        .map {
            UserHotelRoleDto(
                hotelId   = it[Hotels.id],
                hotelName = it[Hotels.name],
                role      = it[UserHotelRoles.role]
            )
        }
}

private fun createUser(req: CreateUserRequest): UserDto = transaction {
    val newId = Users.insert {
        it[Users.name]         = req.name
        it[Users.email]        = req.email
        it[Users.appRole]      = req.appRole
        it[Users.passwordHash] = PasswordHasher.hash(req.password)
    } get Users.id

    val createdAt = Users.selectAll()
        .where { Users.id eq newId }
        .first()[Users.createdAt]

    UserDto(id = newId, name = req.name, email = req.email,
            appRole = req.appRole, createdAt = createdAt.format(dtFormatter))
}

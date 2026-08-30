package org.julsz.smnt.routes

import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import org.julsz.smnt.ChangePasswordRequest
import org.julsz.smnt.CreateUserRequest
import org.julsz.smnt.LoginRequest
import org.julsz.smnt.SetPasswordRequest
import org.julsz.smnt.TestDb
import org.julsz.smnt.UserDto
import org.julsz.smnt.anonJsonClient
import org.julsz.smnt.auth.LoginRateLimiter
import org.julsz.smnt.configureApp
import org.julsz.smnt.db.Users
import org.julsz.smnt.insertUser
import org.julsz.smnt.jsonClient
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals

class UserRoutesTest {

    @Before
    fun setup() {
        TestDb.init()
        TestDb.reset()
        LoginRateLimiter.reset()
    }

    @Test
    fun `create user requires a password and defaults app role to user`() = testApplication {
        application { configureApp() }
        insertUser("caller@test.local")
        val client = jsonClient("caller@test.local")

        val created = client.post("/api/users") {
            contentType(ContentType.Application.Json)
            setBody(CreateUserRequest(name = "New Person", email = "new@test.local", password = "hunter2xyz"))
        }.body<UserDto>()

        assertEquals("user", created.appRole)
        assertEquals("new@test.local", created.email)

        // The password set at creation authenticates immediately — no bootstrap step.
        val login = jsonClient("new@test.local", password = "hunter2xyz").get("/api/users/me")
        assertEquals(HttpStatusCode.OK, login.status)
    }

    @Test
    fun `create user rejects a too-short password`() = testApplication {
        application { configureApp() }
        insertUser("caller@test.local")

        val res = jsonClient("caller@test.local").post("/api/users") {
            contentType(ContentType.Application.Json)
            setBody(CreateUserRequest(name = "X", email = "x@test.local", password = "short"))
        }
        assertEquals(HttpStatusCode.BadRequest, res.status)
    }

    @Test
    fun `users me returns the authenticated principal`() = testApplication {
        application { configureApp() }
        insertUser("me@test.local", appRole = "admin", name = "Me")
        val client = jsonClient("me@test.local")

        val me = client.get("/api/users/me").body<UserDto>()
        assertEquals("me@test.local", me.email)
        assertEquals("admin", me.appRole)
    }

    @Test
    fun `login endpoint returns the user for valid credentials and 401 otherwise`() = testApplication {
        application { configureApp() }
        insertUser("staff@test.local", appRole = "user", name = "Staff", password = "correct-horse")

        val ok = anonJsonClient().post("/api/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(LoginRequest("staff@test.local", "correct-horse"))
        }
        assertEquals(HttpStatusCode.OK, ok.status)
        assertEquals("staff@test.local", ok.body<UserDto>().email)

        val bad = anonJsonClient().post("/api/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(LoginRequest("staff@test.local", "wrong"))
        }
        assertEquals(HttpStatusCode.Unauthorized, bad.status)
    }

    @Test
    fun `login is rate limited after repeated attempts`() = testApplication {
        application { configureApp() }
        insertUser("target@test.local", appRole = "user", password = "correct-horse")

        repeat(5) {
            anonJsonClient().post("/api/auth/login") {
                contentType(ContentType.Application.Json)
                setBody(LoginRequest("target@test.local", "wrong"))
            }
        }
        val limited = anonJsonClient().post("/api/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(LoginRequest("target@test.local", "correct-horse"))
        }
        assertEquals(HttpStatusCode.TooManyRequests, limited.status)
    }

    @Test
    fun `an account with no password hash cannot authenticate`() = testApplication {
        application { configureApp() }
        // Simulate a legacy row: insert with a password, then blank the hash directly.
        insertUser("legacy@test.local", appRole = "user")
        transaction {
            Users.update({ Users.email eq "legacy@test.local" }) { it[Users.passwordHash] = null }
        }
        val res = anonJsonClient().post("/api/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(LoginRequest("legacy@test.local", "anything"))
        }
        assertEquals(HttpStatusCode.Unauthorized, res.status)
    }

    @Test
    fun `admin can reset another user's password`() = testApplication {
        application { configureApp() }
        insertUser("admin@test.local", appRole = "admin")
        val targetId = insertUser("target2@test.local", appRole = "user", password = "old-password")

        val reset = jsonClient("admin@test.local").put("/api/users/$targetId/password") {
            contentType(ContentType.Application.Json)
            setBody(SetPasswordRequest("brand-new-pass"))
        }
        assertEquals(HttpStatusCode.NoContent, reset.status)

        assertEquals(
            HttpStatusCode.Unauthorized,
            anonJsonClient().post("/api/auth/login") {
                contentType(ContentType.Application.Json)
                setBody(LoginRequest("target2@test.local", "old-password"))
            }.status
        )
        assertEquals(
            HttpStatusCode.OK,
            anonJsonClient().post("/api/auth/login") {
                contentType(ContentType.Application.Json)
                setBody(LoginRequest("target2@test.local", "brand-new-pass"))
            }.status
        )
    }

    @Test
    fun `non-admin cannot reset a password`() = testApplication {
        application { configureApp() }
        insertUser("plain@test.local", appRole = "user")
        val victimId = insertUser("victim@test.local", appRole = "user")

        val res = jsonClient("plain@test.local").put("/api/users/$victimId/password") {
            contentType(ContentType.Application.Json)
            setBody(SetPasswordRequest("i-took-over"))
        }
        assertEquals(HttpStatusCode.Forbidden, res.status)
    }

    @Test
    fun `self-service password change requires the current password`() = testApplication {
        application { configureApp() }
        insertUser("self@test.local", appRole = "user", password = "current-pass")
        val client = jsonClient("self@test.local", password = "current-pass")

        val wrong = client.put("/api/users/me/password") {
            contentType(ContentType.Application.Json)
            setBody(ChangePasswordRequest(currentPassword = "nope", newPassword = "next-pass"))
        }
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)

        val ok = client.put("/api/users/me/password") {
            contentType(ContentType.Application.Json)
            setBody(ChangePasswordRequest(currentPassword = "current-pass", newPassword = "next-pass"))
        }
        assertEquals(HttpStatusCode.NoContent, ok.status)
    }

    @Test
    fun `user list is admin only`() = testApplication {
        application { configureApp() }
        insertUser("plain2@test.local", appRole = "user")
        assertEquals(
            HttpStatusCode.Forbidden,
            jsonClient("plain2@test.local").get("/api/users").status
        )
    }
}

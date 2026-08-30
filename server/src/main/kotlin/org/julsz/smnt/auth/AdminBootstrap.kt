package org.julsz.smnt.auth

import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import org.julsz.smnt.db.Users
import org.slf4j.LoggerFactory
import java.time.LocalDateTime

private val log = LoggerFactory.getLogger("org.julsz.smnt.auth.AdminBootstrap")

/**
 * First-run / recovery hook for the removed first-login bootstrap. When both
 * `RESERVEO_ADMIN_EMAIL` and `RESERVEO_ADMIN_PASSWORD` are set:
 *  - if no user with that email exists, create one with `app_role = admin` and that password;
 *  - if the user exists but has no password hash, set it;
 *  - if the user already has a password, do nothing.
 * Safe to leave the env vars in place — an existing password is never overwritten.
 * No-op when either var is missing.
 */
fun bootstrapAdminPassword(
    email: String? = System.getenv("RESERVEO_ADMIN_EMAIL"),
    password: String? = System.getenv("RESERVEO_ADMIN_PASSWORD"),
) {
    if (email.isNullOrBlank() || password.isNullOrBlank()) return
    PasswordPolicy.validate(password)?.let {
        log.warn("RESERVEO_ADMIN_PASSWORD rejected: {} — skipping admin bootstrap", it)
        return
    }
    transaction {
        val row = Users.selectAll().where { Users.email eq email }.firstOrNull()
        when {
            row == null -> {
                Users.insert {
                    it[Users.name]         = "Admin"
                    it[Users.email]        = email
                    it[Users.appRole]      = "admin"
                    it[Users.passwordHash] = PasswordHasher.hash(password)
                    it[Users.createdAt]    = LocalDateTime.now()
                }
                log.info("Admin bootstrap: created admin account '{}'", email)
            }
            row[Users.passwordHash].isNullOrBlank() -> {
                Users.update({ Users.id eq row[Users.id] }) { it[passwordHash] = PasswordHasher.hash(password) }
                log.info("Admin bootstrap: set initial password for '{}'", email)
            }
            else -> log.info("Admin bootstrap: '{}' already has a password — nothing to do", email)
        }
    }
}

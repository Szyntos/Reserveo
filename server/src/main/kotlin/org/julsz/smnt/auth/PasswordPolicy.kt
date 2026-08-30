package org.julsz.smnt.auth

/** Minimal password rules, enforced server-side on create / reset / change. */
object PasswordPolicy {
    const val MIN_LENGTH = 8

    /** Returns a human-readable error if the password is unacceptable, or null if it's fine. */
    fun validate(password: String): String? = when {
        password.length < MIN_LENGTH -> "Password must be at least $MIN_LENGTH characters"
        else -> null
    }
}

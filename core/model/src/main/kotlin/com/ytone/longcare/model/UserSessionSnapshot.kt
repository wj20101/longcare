package com.ytone.longcare.model

/** Network authentication uses user. A same-account credential refresh retains the business login. */
class UserSessionSnapshot(
    val generation: Long,
    val user: User?,
    val accountSession: UserAccountSession? = null,
    val isResolved: Boolean = true,
) {
    companion object {
        val Unresolved = UserSessionSnapshot(0L, null, isResolved = false)
    }

    // Credentials are only used to build the encrypted header, never to identify/log a request.
    override fun toString(): String = "UserSessionSnapshot(generation=$generation, authenticated=${user != null})"
}

/** A login owns one instance across credential refreshes. Even a same-account relogin owns a new one. */
class UserAccountSession(val companyId: Int, val accountId: Int, val userId: Int, val startedAtElapsedRealtime: Long) {
    // SDK source timestamps are truncated to milliseconds. The login millisecond is ambiguous.
    val firstSourceElapsedRealtime: Long get() = startedAtElapsedRealtime + 1L
    fun belongsTo(user: User?): Boolean =
        user != null && companyId == user.companyId && accountId == user.accountId && userId == user.userId
}

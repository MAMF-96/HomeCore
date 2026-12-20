package com.homecore.server.api

import kotlinx.coroutines.CompletableDeferred

/** One authenticated WebSocket connection that a revocation can close. */
class RevocableSession {
    private val revoked = CompletableDeferred<Unit>()

    /** Completes when the token of this session is revoked. */
    suspend fun awaitRevoked() = revoked.await()

    fun revoke() {
        revoked.complete(Unit)
    }
}

/** Open authenticated WebSocket sessions by the SHA-256 of the token they authenticated with. */
class WsSessionRegistry {
    private val byDigest = HashMap<String, MutableSet<RevocableSession>>()

    @Synchronized
    fun add(digest: String, session: RevocableSession) {
        byDigest.getOrPut(digest) { HashSet() } += session
    }

    @Synchronized
    fun remove(digest: String, session: RevocableSession) {
        val set = byDigest[digest] ?: return
        set -= session
        if (set.isEmpty()) byDigest.remove(digest)
    }

    /** Closes every session whose token digest is in [digests]. */
    fun revoke(digests: Set<String>) {
        val sessions = synchronized(this) { digests.flatMap { byDigest.remove(it).orEmpty() } }
        sessions.forEach { it.revoke() }
    }

    @Synchronized
    fun count(): Int = byDigest.values.sumOf { it.size }
}

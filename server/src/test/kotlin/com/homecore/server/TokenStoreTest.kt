package com.homecore.server

import com.homecore.server.auth.TokenStore
import com.homecore.smarthome.storage.InMemoryKeyValueStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TokenStoreTest {

    @Test
    fun ownerTokenIsReturnedOnlyOnFirstStart() {
        val store = InMemoryKeyValueStore()
        val first = TokenStore(store)
        val owner = assertNotNull(first.bootstrapOwner())
        assertTrue(first.verify(owner))

        val restarted = TokenStore(store)
        assertNull(restarted.bootstrapOwner(), "no second owner token on restart")
        assertTrue(restarted.verify(owner), "the token keeps working after restart")
        assertEquals(1, restarted.count())
    }

    @Test
    fun onlyTheHashIsPersisted() {
        val store = InMemoryKeyValueStore()
        val owner = assertNotNull(TokenStore(store).bootstrapOwner())
        val persisted = store.snapshot().values.joinToString("\n")
        assertFalse(persisted.contains(owner), "raw token must not be written to the data dir")
        assertTrue(persisted.contains(TokenStore.sha256Hex(owner)))
    }

    @Test
    fun rejectsUnknownBlankAndNullTokens() {
        val store = InMemoryKeyValueStore()
        val tokens = TokenStore(store)
        val owner = assertNotNull(tokens.bootstrapOwner())
        assertFalse(tokens.verify(null))
        assertFalse(tokens.verify(""))
        assertFalse(tokens.verify("  "))
        assertFalse(tokens.verify(owner.dropLast(1)))
        assertFalse(tokens.verify(owner + "x"))
    }

    @Test
    fun additionalTokensVerifyIndependently() {
        val store = InMemoryKeyValueStore()
        val tokens = TokenStore(store)
        val owner = assertNotNull(tokens.bootstrapOwner())
        val phone = tokens.create("phone")
        assertNotEquals(owner, phone)
        assertTrue(tokens.verify(phone))
        assertTrue(tokens.verify(owner))
        assertEquals(2, tokens.count())
    }

    private fun assertNotEquals(a: Any, b: Any) = assertFalse(a == b)
}

package com.homecore.server

import com.homecore.server.api.ClientAddress
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `local_only` webhooks: which requests count as LAN-local (separate from the rate-limit client address). */
class WebhookLocalityTest {
    private val proxies = setOf("10.0.0.2")

    @Test
    fun directPeersAreJudgedByTheirOwnAddress() {
        assertTrue(ClientAddress.isLocal("192.168.1.5", null, emptySet()))
        // A forwarding header from a direct, non-proxy peer is ignored.
        assertFalse(ClientAddress.isLocal("203.0.113.9", "192.168.1.5", emptySet()))
        assertTrue(ClientAddress.isLocal("192.168.1.5", "203.0.113.9", emptySet()))
    }

    @Test
    fun loopbackNeedsAForwardedLanClient() {
        assertTrue(ClientAddress.isLocal("127.0.0.1", "192.168.1.20", emptySet()))
        assertFalse(ClientAddress.isLocal("127.0.0.1", null, emptySet()))
        assertFalse(ClientAddress.isLocal("127.0.0.1", "", emptySet()))
        assertFalse(ClientAddress.isLocal("127.0.0.1", "not-an-ip", emptySet()))
        assertFalse(ClientAddress.isLocal("127.0.0.1", "203.0.113.9", emptySet()))
        assertFalse(ClientAddress.isLocal("127.0.0.1", "192.168.1.20, 203.0.113.9", emptySet()))
    }

    @Test
    fun trustedProxiesFollowTheSameRules() {
        assertTrue(ClientAddress.isLocal("10.0.0.2", "203.0.113.9, 192.168.1.4", proxies))
        assertFalse(ClientAddress.isLocal("10.0.0.2", "192.168.1.4, 203.0.113.9", proxies))
        assertFalse(ClientAddress.isLocal("10.0.0.2", null, proxies))
        assertFalse(ClientAddress.isLocal("10.0.0.2", "garbage, 192.168.1.4", proxies))
    }
}

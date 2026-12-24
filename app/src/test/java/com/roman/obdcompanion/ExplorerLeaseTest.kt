package com.roman.obdcompanion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Explorer adapter lease (v1.8.0): generation token + 90 s expiry
 * replaces the boolean explorerHold. A fake clock drives expiry, so
 * no test waits in real time.
 */
class ExplorerLeaseTest {

    private var now = 1_000_000L
    private fun lease() = ExplorerLease { now }

    @Test fun acquireHoldsAndReleaseFrees() {
        val l = lease()
        assertFalse(l.held())
        val token = l.acquire()
        assertNotEquals(0L, token)
        assertTrue(l.held())
        l.release(token)
        assertFalse(l.held())
    }

    @Test fun newAcquireSupersedesOldToken() {
        val l = lease()
        val old = l.acquire()
        val new = l.acquire()
        assertNotEquals(old, new)
        // The stale holder can neither renew nor release the new lease.
        assertFalse(l.renew(old))
        l.release(old)
        assertTrue(l.held())
        assertTrue(l.renew(new))
        l.release(new)
        assertFalse(l.held())
    }

    @Test fun leaseExpiresAfter90sWithoutRenew() {
        val l = lease()
        l.acquire()
        now += ExplorerLease.TTL_MS - 1
        assertTrue(l.held())
        now += 1 // exactly at the deadline: expired
        assertFalse(l.held())
    }

    @Test fun renewExtendsFromRenewTime() {
        val l = lease()
        val token = l.acquire()
        now += 80_000
        assertTrue(l.renew(token))
        now += 80_000 // 160 s after acquire, 80 s after renew
        assertTrue(l.held())
        now += 10_000 // 90 s after the renew
        assertFalse(l.held())
    }

    @Test fun renewAfterExpiryFailsAndDoesNotResurrect() {
        val l = lease()
        val token = l.acquire()
        now += ExplorerLease.TTL_MS + 1
        assertFalse(l.renew(token))
        assertFalse(l.held())
        // Re-acquiring after expiry mints a fresh, working token.
        val fresh = l.acquire()
        assertNotEquals(token, fresh)
        assertTrue(l.held())
        assertTrue(l.renew(fresh))
    }

    @Test fun bogusTokensDoNothing() {
        val l = lease()
        assertFalse(l.renew(0L))
        l.release(0L)
        val token = l.acquire()
        assertFalse(l.renew(token + 999))
        l.release(token + 999)
        assertTrue(l.held())
    }

    @Test fun clearDropsLeaseAndStalesOldToken() {
        val l = lease()
        val token = l.acquire()
        l.clear() // service shutdown
        assertFalse(l.held())
        assertFalse(l.renew(token))
        // A lease taken after the clear is a new generation: the old
        // token still cannot release it.
        val next = l.acquire()
        l.release(token)
        assertTrue(l.held())
        l.release(next)
        assertFalse(l.held())
    }

    @Test fun tokensAreMonotonicGenerations() {
        val l = lease()
        val a = l.acquire(); l.release(a)
        val b = l.acquire(); l.release(b)
        val c = l.acquire()
        assertTrue(a < b && b < c)
        assertEquals(90_000L, ExplorerLease.TTL_MS)
    }

    /** The companion API ExplorerActivity uses, end to end. */
    @Test fun companionApiSmoke() {
        val first = ObdService.acquireExplorerLease()
        try {
            assertTrue(ObdService.explorerHeld())
            val second = ObdService.acquireExplorerLease()
            try {
                assertNotEquals(first, second)
                assertFalse(ObdService.renewExplorerLease(first))
                ObdService.releaseExplorerLease(first) // stale: no-op
                assertTrue(ObdService.explorerHeld())
                assertTrue(ObdService.renewExplorerLease(second))
            } finally {
                ObdService.releaseExplorerLease(second)
            }
            assertFalse(ObdService.explorerHeld())
        } finally {
            ObdService.releaseExplorerLease(first)
        }
    }
}

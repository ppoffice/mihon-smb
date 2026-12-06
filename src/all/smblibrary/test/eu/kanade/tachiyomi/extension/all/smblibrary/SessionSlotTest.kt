package eu.kanade.tachiyomi.extension.all.smblibrary

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.common.SMBRuntimeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class SessionSlotTest {
    private class FakeSession(val key: String) {
        var usable = true
        var closed = 0
    }

    private class Harness(idleLimitNanos: Long = Long.MAX_VALUE, openDelayMillis: Long = 0L) {
        var now = 0L
        val opened = mutableListOf<FakeSession>()
        var failNextOpen = false
        val slot = SessionSlot<String, FakeSession>(
            open = { key ->
                if (failNextOpen) {
                    failNextOpen = false
                    throw IOException("connect failed")
                }
                if (openDelayMillis > 0) Thread.sleep(openDelayMillis)
                FakeSession(key).also { synchronized(opened) { opened += it } }
            },
            isUsable = { it.usable },
            close = { it.closed++ },
            idleLimitNanos = idleLimitNanos,
            nanoTime = { now },
        )
    }

    @Test
    fun sameKeyReusesOneSession() {
        val h = Harness()
        val first = h.slot.acquire("a")
        val second = h.slot.acquire("a")

        assertSame(first.session, second.session)
        assertFalse(first.reused)
        assertTrue(second.reused)
        first.close()
        second.close()
        h.slot.acquire("a").use { assertSame(h.opened.single(), it.session) }
        assertEquals(0, h.opened.single().closed)
    }

    @Test
    fun releasingOneLeaseDoesNotCloseASessionOthersStillUse() {
        val h = Harness()
        val page1 = h.slot.acquire("a")
        val page2 = h.slot.acquire("a")

        page1.close()
        page1.close()

        assertEquals(0, page2.session.closed)
        page2.close()
        assertEquals(0, h.opened.single().closed)
    }

    @Test
    fun changedConfigOpensANewSessionAndClosesTheOldOneWhenItsLastUserIsDone() {
        val h = Harness()
        val old = h.slot.acquire("a")

        val fresh = h.slot.acquire("b")

        assertEquals(listOf("a", "b"), h.opened.map { it.key })
        assertFalse(fresh.reused)
        assertEquals(0, old.session.closed)
        old.close()
        assertEquals(1, old.session.closed)
        fresh.close()
        assertEquals(0, fresh.session.closed)
    }

    @Test
    fun changedConfigClosesAnIdleOldSessionRightAway() {
        val h = Harness()
        h.slot.acquire("a").close()

        h.slot.acquire("b").close()

        assertEquals(1, h.opened[0].closed)
        assertEquals(0, h.opened[1].closed)
    }

    @Test
    fun invalidatedSessionIsNotHandedOutAgainAndClosesAfterTheLastLease() {
        val h = Harness()
        val failing = h.slot.acquire("a")
        val other = h.slot.acquire("a")

        failing.invalidate()
        assertTrue(other.isBroken)
        failing.close()
        assertEquals(0, h.opened[0].closed)

        val next = h.slot.acquire("a")
        assertFalse(next.reused)
        assertEquals(2, h.opened.size)

        other.close()
        assertEquals(1, h.opened[0].closed)
        next.close()
        assertEquals(0, h.opened[1].closed)
    }

    @Test
    fun unusableSessionIsReplaced() {
        val h = Harness()
        h.slot.acquire("a").close()
        h.opened[0].usable = false

        h.slot.acquire("a").use { assertSame(h.opened[1], it.session) }

        assertEquals(1, h.opened[0].closed)
    }

    @Test
    fun idleSessionExpiresButABusyOneDoesNot() {
        val h = Harness(idleLimitNanos = 100)
        val busy = h.slot.acquire("a")
        h.now = 1_000
        h.slot.acquire("a").use { assertTrue(it.reused) }

        h.now = 1_050
        busy.close()
        h.now = 1_150
        h.slot.acquire("a").use { assertTrue(it.reused) }

        h.now = 1_300
        h.slot.acquire("a").use { assertFalse(it.reused) }
        assertEquals(1, h.opened[0].closed)
    }

    @Test
    fun failedOpenLeavesSlotEmptyAndStillClosesTheRetiredSession() {
        val h = Harness()
        h.slot.acquire("a").close()
        h.failNextOpen = true

        assertThrows(IOException::class.java) { h.slot.acquire("b") }

        assertEquals(1, h.opened[0].closed)
        h.slot.acquire("b").use { assertFalse(it.reused) }
    }

    @Test
    fun concurrentRequestsShareOneNewSession() {
        val h = Harness(openDelayMillis = 100)
        val pool = Executors.newFixedThreadPool(6)
        val start = CountDownLatch(1)
        try {
            val leases = (1..6).map { pool.submit<SessionSlot<String, FakeSession>.Lease> { start.await(); h.slot.acquire("a") } }
            start.countDown()
            val sessions = leases.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, h.opened.size)
            assertEquals(1, sessions.count { !it.reused })
            sessions.forEach { it.close() }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun onlyConnectionAndSessionFailuresBreakTheSharedSession() {
        val repository = SmbRepository()

        assertTrue(repository.breaksSession(TransportException(IOException("reset"))))
        assertTrue(repository.breaksSession(SMBRuntimeException(TransportException(TimeoutException()))))
        assertTrue(repository.breaksSession(apiError(NtStatus.STATUS_NETWORK_SESSION_EXPIRED)))
        assertTrue(repository.breaksSession(apiError(NtStatus.STATUS_USER_SESSION_DELETED)))
        assertTrue(repository.breaksSession(apiError(NtStatus.STATUS_NETWORK_NAME_DELETED)))
        assertFalse(repository.breaksSession(apiError(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND)))
        assertFalse(repository.breaksSession(apiError(NtStatus.STATUS_ACCESS_DENIED)))
        assertFalse(repository.breaksSession(SmbLibraryException.PathMissing("x", apiError(NtStatus.STATUS_OBJECT_PATH_NOT_FOUND))))
        assertTrue(repository.breaksSession(SmbLibraryException.ReadDisconnected("x", TransportException("closed"))))
    }

    private fun apiError(status: NtStatus) = SMBApiException(status.value, SMB2MessageCommandCode.SMB2_CREATE, "failed", null)
}

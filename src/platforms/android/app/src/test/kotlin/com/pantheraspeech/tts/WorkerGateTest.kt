package com.pantheraspeech.tts

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** While engine data is being replaced or removed, no engine worker may
 * start: one that did would open the old folder, or half of it, and nothing
 * would retire it afterwards -- the fault the retirement was there to stop,
 * in a narrower window (found by review).  The gate is what get() waits on. */
class WorkerGateTest {
    @Test fun anOpenGateLetsEverybodyThrough() {
        assertTrue(WorkerGate().await(10))
    }

    @Test fun nothingPassesWhileItIsHeldAndEverythingDoesAfter() {
        val gate = WorkerGate()
        val inside = CountDownLatch(1)
        val leave = CountDownLatch(1)
        val passed = CountDownLatch(1)
        val holder = Thread { gate.held { inside.countDown(); leave.await(5, TimeUnit.SECONDS) } }
        holder.start()
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        var answer: Boolean? = null
        val waiter = Thread { answer = gate.await(5000); passed.countDown() }
        waiter.start()
        assertFalse("a worker could start during the swap", passed.await(300, TimeUnit.MILLISECONDS))
        leave.countDown()
        assertTrue(passed.await(5, TimeUnit.SECONDS))
        assertEquals(true, answer)
        holder.join(5000)
    }

    @Test fun aWaitThatOutlastsItsPatienceSaysSo() {
        val gate = WorkerGate()
        val inside = CountDownLatch(1)
        val leave = CountDownLatch(1)
        val holder = Thread { gate.held { inside.countDown(); leave.await(5, TimeUnit.SECONDS) } }
        holder.start()
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        assertFalse(gate.await(100))
        leave.countDown()
        holder.join(5000)
        assertTrue(gate.await(10))
    }

    @Test fun twoHoldersBothHaveToLetGo() {
        val gate = WorkerGate()
        val firstIn = CountDownLatch(1)
        val firstOut = CountDownLatch(1)
        val secondWaiting = CountDownLatch(1)
        val secondIn = CountDownLatch(1)
        val secondOut = CountDownLatch(1)
        val first = Thread { gate.held { firstIn.countDown(); firstOut.await(5, TimeUnit.SECONDS) } }
        first.start()
        assertTrue(firstIn.await(5, TimeUnit.SECONDS))
        val second = Thread {
            secondWaiting.countDown()
            gate.held { secondIn.countDown(); secondOut.await(5, TimeUnit.SECONDS) }
        }
        second.start()
        assertTrue(secondWaiting.await(5, TimeUnit.SECONDS))
        // One at a time: the second swap does not begin under the first.
        assertFalse("two swaps of one folder ran together", secondIn.await(300, TimeUnit.MILLISECONDS))
        assertTrue(gate.shut)
        firstOut.countDown()
        assertTrue(secondIn.await(5, TimeUnit.SECONDS))
        first.join(5000)
        // The first has gone and the second has not: still shut.
        assertTrue("the gate opened with a holder still inside", gate.shut)
        assertFalse(gate.await(50))
        secondOut.countDown()
        second.join(5000)
        assertFalse(gate.shut)
        assertTrue(gate.await(10))
    }

    @Test fun aHolderMayHoldAgain() {
        val gate = WorkerGate()
        assertFalse(gate.held { gate.held { gate.await(50) } })
        assertTrue(gate.await(10))
    }

    @Test fun aHolderThatThrowsStillLetsGo() {
        val gate = WorkerGate()
        try { gate.held { error("the swap failed") } } catch (e: IllegalStateException) { /* expected */ }
        assertTrue(gate.await(10))
    }
}

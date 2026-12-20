// What keeps an engine worker from starting while engine data is being
// replaced or removed.  No Android in it, so the JVM tests run it.
//
// Retiring the worker before the folders change is not enough on its own.
// Every utterance asks for the worker, and asking starts one: a screen reader
// that is speaking -- it announces the import's progress with this very
// engine -- sends its next utterance the moment the old worker dies, and the
// worker that starts for it opens the old folder, or half of it.  Nothing
// retired that one afterwards.  So the swap is done with the gate held, and
// whoever wants that generation's worker waits at its gate until the last folder is in place.
package com.pantheraspeech.tts

class WorkerGate {
    private val lock = Object()
    private val turn = Any()
    private var holders = 0

    /** Run `block` with the gate shut.  The gate shuts as soon as a holder
     * arrives and opens when the last one leaves, whether it returned or
     * threw; **the blocks themselves run one at a time**, because two of
     * them are two swaps of the same folder -- an import and a move in from
     * the inbox -- and each deletes what the other has just put in place. */
    fun <T> held(block: () -> T): T {
        synchronized(lock) { holders++ }
        try {
            return synchronized(turn) { block() }
        } finally {
            synchronized(lock) { holders--; lock.notifyAll() }
        }
    }

    /** Whether the gate is shut at this instant.  For a caller that must
     * decide and act as one step under a lock of its own: see get(). */
    val shut: Boolean get() = synchronized(lock) { holders > 0 }

    /** Wait for the gate to be open, at most `millis`.  -> true when it is.
     * False is for the caller to turn into an error: a swap that takes this
     * long has gone wrong, and speech must not hang on it for ever. */
    fun await(millis: Long): Boolean = synchronized(lock) {
        val deadline = System.nanoTime() + millis * 1_000_000
        while (holders > 0) {
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) return@synchronized false
            lock.wait(left)
        }
        true
    }
}

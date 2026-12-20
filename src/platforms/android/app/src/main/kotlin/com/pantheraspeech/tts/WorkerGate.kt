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
    private var holders = 0

    /** Run `block` with the gate shut.  Holders nest and overlap; the gate
     * opens when the last one leaves, whether it returned or threw. */
    fun <T> held(block: () -> T): T {
        synchronized(lock) { holders++ }
        try {
            return block()
        } finally {
            synchronized(lock) { holders--; lock.notifyAll() }
        }
    }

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

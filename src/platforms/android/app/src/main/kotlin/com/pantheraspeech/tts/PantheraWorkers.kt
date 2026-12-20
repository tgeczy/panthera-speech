package com.pantheraspeech.tts

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One binding owner per generation. A retired connection stays in the map
 * until its Binder dies, so a replacement cannot bind the exiting process. */
internal object PantheraWorkers {
    private val lock = Any()
    private class Connection(val context: Context) : ServiceConnection {
        val ready = CountDownLatch(1)
        val closed = CountDownLatch(1)
        var api: IPantheraWorker? = null
        var bound = false
        var retired = false
        /** Stopped on purpose, by restart(): not a binding that failed. */
        var stopped = false

        override fun onServiceConnected(name: ComponentName, binder: IBinder) = synchronized(lock) {
            if (retired) return@synchronized
            api = IPantheraWorker.Stub.asInterface(binder)
            try {
                binder.linkToDeath({ disconnected() }, 0)
            } catch (_: android.os.DeadObjectException) {
                disconnected()
            }
            ready.countDown()
        }
        private fun unbind() {
            if (bound) {
                context.unbindService(this)
                bound = false
            }
        }
        private fun disconnected() = synchronized(lock) {
            retired = true
            unbind()
            ready.countDown()
            closed.countDown()
        }
        override fun onServiceDisconnected(name: ComponentName) { disconnected() }
        override fun onBindingDied(name: ComponentName) = synchronized(lock) { retire() }
        override fun onNullBinding(name: ComponentName) { disconnected() }

        // Called under lock. Never await Binder death while holding it: the
        // death recipient needs this lock, and cancellation must return promptly.
        fun retire() {
            if (retired) return
            retired = true
            unbind() // Drop BIND_AUTO_CREATE BEFORE intentionally killing it.
            ready.countDown()
            val target = api
            if (target == null || !target.asBinder().isBinderAlive) {
                closed.countDown()
                return
            }
            android.util.Log.i("PantheraEngine", "Retiring unbound engine worker")
            try { target.shutdown() } catch (_: android.os.DeadObjectException) {
                closed.countDown()
            }
        }
    }
    private val connections = mutableMapOf<String, Connection>()

    /** Identity matters: a late cancellation must never retire a replacement. */
    fun retire(api: IPantheraWorker) = synchronized(lock) {
        connections.values.firstOrNull { it.api?.asBinder() === api.asBinder() }?.retire()
        Unit
    }

    fun restart(generation: String) {
        val connection = synchronized(lock) { connections[generation]?.also { it.stopped = true; it.retire() } } ?: return
        check(connection.closed.await(10, TimeUnit.SECONDS)) { "Engine worker did not stop" }
        synchronized(lock) { if (connections[generation] === connection) connections.remove(generation) }
    }

    private val gates = mutableMapOf<String, WorkerGate>()
    private fun gate(generation: String) = synchronized(lock) { gates.getOrPut(generation) { WorkerGate() } }

    /** Run `block` -- this generation's folder being replaced, or removed --
     * with its worker gone and none able to start until it returns: see
     * WorkerGate.  One gate per generation, so the others go on speaking.
     * The gate shuts first, so nothing can start between the old worker
     * dying and the block beginning.  Retiring is best effort, as it always
     * was: a generation never spoken has no worker, and one that will not
     * stop is no reason to refuse an import that is already on disk. */
    fun <T> whileStopped(generation: String, block: () -> T): T = gate(generation).held {
        try { restart(generation) }
        catch (e: Throwable) { android.util.Log.w("PantheraEngine", "worker for $generation did not retire", e) }
        block()
    }

    // Synthesis callers are serialized. Lifecycle callbacks and stop are not.
    fun get(context: Context, generation: String): IPantheraWorker {
        check(Looper.myLooper() != Looper.getMainLooper())
        val ctx = context.applicationContext
        while (true) {
            // Not while this generation's folder is being replaced or removed:
            // a worker started now would map the old engine, or half of one.
            check(gate(generation).await(30_000)) { "Engine data is being replaced: $generation" }
            val connection = synchronized(lock) {
                // **Again, under the lock**, so that deciding and binding are
                // one step.  Waiting at the gate and then binding left a gap:
                // a swap could begin in it, find no worker registered to
                // retire, and go ahead while this thread bound one.  Now
                // either this worker is registered before the swap looks --
                // and is retired by it -- or the gate is seen shut here and
                // nothing is bound.
                if (gate(generation).shut) return@synchronized null
                connections[generation] ?: Connection(ctx).also { connection ->
                    val service = when (generation) {
                        "tiger" -> TigerWorkerService::class.java
                        "leopard" -> LeopardWorkerService::class.java
                        "snowleopard" -> SnowLeopardWorkerService::class.java
                        "lion" -> LionWorkerService::class.java
                        else -> error("Unknown generation: $generation")
                    }
                    connection.bound = ctx.bindService(Intent(ctx, service), connection, Context.BIND_AUTO_CREATE)
                    check(connection.bound) { "Engine binding failed" }
                    connections[generation] = connection
                }
            } ?: continue
            if (!connection.ready.await(30, TimeUnit.SECONDS)) {
                synchronized(lock) { connection.retire() }
                error("Engine connection timed out")
            }
            synchronized(lock) {
                if (!connection.retired) {
                    connection.api?.let { if (it.asBinder().isBinderAlive) return it }
                    connection.retire()
                }
            }
            check(connection.closed.await(10, TimeUnit.SECONDS)) { "Engine worker did not stop" }
            synchronized(lock) { if (connections[generation] === connection) connections.remove(generation) }
            // A failed initial binding is an error, not an unbounded respawn loop.
            // One stopped on purpose while it was still binding -- a swap began --
            // is neither: back to the gate, and a new worker after the swap.  It
            // used to be taken for a failure, and cost the utterance.
            check(connection.api != null || connection.stopped) { "Engine connection failed" }
        }
    }
}

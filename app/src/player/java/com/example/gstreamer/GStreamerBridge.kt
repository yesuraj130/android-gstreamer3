package com.example.gstreamer

import android.content.Context
import android.util.Log
import android.view.Surface
import org.freedesktop.gstreamer.GStreamer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

object GStreamerBridge {
    private const val TAG = "GStreamerPlayer"
    const val SLOT_COUNT = 2
    private const val GEN_MASK = 0x7FFFFFFFL

    private external fun nativeCheckGStreamerInit(): Boolean
    private external fun nativeSetSurfaceForSlot(slot: Int, surface: Surface)
    private external fun nativeClearSurfaceForSlot(slot: Int)
    private external fun nativeStartPipelineForSlot(slot: Int, pipelineDesc: String, gen: Long): String?
    private external fun nativeStopPipelineForSlot(slot: Int, gen: Long)
    private external fun nativeCompleteHandoff(
        oldSlot: Int,
        oldStopGen: Long,
        newSlot: Int,
        newExpectedGen: Long,
        realSurface: Surface
    ): Boolean
    private external fun nativeBindSlotSurface(
        slot: Int,
        expectedGen: Long,
        surface: Surface,
        expose: Boolean,
        quiescePad: Boolean
    ): Boolean
    private external fun nativeGetLiveStatsForSlot(slot: Int): String?

    // Separate cached pool so a blocked network start (e.g., unreachable tcpclientsrc) never wedges stop/switch
    private val workerPool = Executors.newCachedThreadPool()
    private val initLock = Any()

    private val sessionSeq = AtomicLong(0L)
    private val activeSessionId = AtomicLong(0L)
    private val slotOpGens = Array(SLOT_COUNT) { AtomicLong(0L) }
    private val cachedSurfaces = arrayOfNulls<Surface>(SLOT_COUNT)

    @Volatile
    private var nativeLoaded = false

    @Volatile
    private var gstInitialized = false

    @Volatile
    private var loadError: String? = null

    interface SessionListener {
        fun onLog(slot: Int, gen: Long, message: String, isError: Boolean)
        fun onError(slot: Int, gen: Long, message: String)
        fun onStateChanged(slot: Int, gen: Long, stateName: String)
        fun onEos(slot: Int, gen: Long)
        fun onFirstFrame(slot: Int, gen: Long)
    }

    @Volatile
    private var activeListener: SessionListener? = null

    private fun sanitizeSlot(slot: Int): Int = if (slot in 0 until SLOT_COUNT) slot else 0

    private fun nextSlotGen(slot: Int): Long {
        val raw = slotOpGens[slot].incrementAndGet() and GEN_MASK
        return if (raw == 0L) slotOpGens[slot].incrementAndGet() and GEN_MASK else raw
    }

    fun createSession(listener: SessionListener): Long {
        val id = sessionSeq.incrementAndGet()
        activeSessionId.set(id)
        activeListener = listener
        return id
    }

    fun isSessionActive(sessionId: Long): Boolean {
        return sessionId != 0L && activeSessionId.get() == sessionId
    }

    fun detachSession(sessionId: Long) {
        if (activeSessionId.compareAndSet(sessionId, 0L)) {
            activeListener = null
        }
    }

    @JvmStatic
    fun onNativeMessage(message: String, isError: Boolean) {
        onNativeSlotMessage(0, slotOpGens[0].get() and GEN_MASK, message, isError)
    }

    @JvmStatic
    fun onNativeStateChanged(stateName: String) {
        onNativeSlotStateChanged(0, slotOpGens[0].get() and GEN_MASK, stateName)
    }

    @JvmStatic
    fun onNativeFirstFrame() {
        onNativeSlotFirstFrame(0, slotOpGens[0].get() and GEN_MASK)
    }

    @JvmStatic
    fun onNativeSlotMessage(slot: Int, gen: Long, message: String, isError: Boolean) {
        val safeSlot = sanitizeSlot(slot)
        val listener = activeListener
        if (isError) {
            Log.e(TAG, "[slot=$safeSlot] $message")
            listener?.onLog(safeSlot, gen, message, true)
            listener?.onError(safeSlot, gen, message)
        } else {
            Log.i(TAG, "[slot=$safeSlot] $message")
            listener?.onLog(safeSlot, gen, message, false)
            if (message.contains("EOS")) {
                listener?.onEos(safeSlot, gen)
            }
        }
    }

    @JvmStatic
    fun onNativeSlotStateChanged(slot: Int, gen: Long, stateName: String) {
        val safeSlot = sanitizeSlot(slot)
        Log.i(TAG, "Pipeline[slot=$safeSlot] state: $stateName")
        activeListener?.onStateChanged(safeSlot, gen, stateName)
    }

    @JvmStatic
    fun onNativeSlotFirstFrame(slot: Int, gen: Long) {
        val safeSlot = sanitizeSlot(slot)
        Log.i(TAG, "First video frame rendered [slot=$safeSlot, gen=$gen]")
        activeListener?.onFirstFrame(safeSlot, gen)
    }

    private fun ensureInitialized(context: Context): String? {
        if (nativeLoaded && gstInitialized) {
            return null
        }

        synchronized(initLock) {
            if (nativeLoaded && gstInitialized) {
                return null
            }

            val appCtx = context.applicationContext
            if (!nativeLoaded) {
                try {
                    System.loadLibrary("gstreamer_android")
                    System.loadLibrary("tutorial-1")
                    nativeLoaded = true
                    loadError = null
                } catch (t: Throwable) {
                    loadError = "Native library load failed: ${t.message}"
                    Log.e(TAG, loadError!!, t)
                    return loadError
                }
            }

            if (!gstInitialized) {
                try {
                    GStreamer.init(appCtx)
                    val ok = nativeCheckGStreamerInit()
                    if (!ok) {
                        return "GStreamer native initialization failed"
                    }
                    gstInitialized = true
                } catch (t: Throwable) {
                    val err = "GStreamer init failed: ${t.message}"
                    Log.e(TAG, err, t)
                    return err
                }
            }

            return null
        }
    }

    fun initAsync(context: Context) {
        val appCtx = context.applicationContext
        workerPool.execute {
            ensureInitialized(appCtx)
            if (nativeLoaded && gstInitialized) {
                for (slot in 0 until SLOT_COUNT) {
                    val surf = synchronized(cachedSurfaces) { cachedSurfaces[slot] }
                    if (surf != null && surf.isValid) {
                        try {
                            nativeSetSurfaceForSlot(slot, surf)
                        } catch (t: Throwable) {
                            Log.e(TAG, "Failed to bind cached surface for slot $slot", t)
                        }
                    }
                }
            }
        }
    }

    fun setSurface(sessionId: Long, slot: Int, surface: Surface) {
        if (!isSessionActive(sessionId)) return
        val safeSlot = sanitizeSlot(slot)
        synchronized(cachedSurfaces) {
            cachedSurfaces[safeSlot] = surface
        }
        workerPool.execute {
            if (!isSessionActive(sessionId)) return@execute
            if (nativeLoaded && gstInitialized && surface.isValid) {
                try {
                    nativeSetSurfaceForSlot(safeSlot, surface)
                } catch (t: Throwable) {
                    Log.e(TAG, "nativeSetSurfaceForSlot($safeSlot) failed", t)
                }
            }
        }
    }

    fun clearSurface(sessionId: Long, slot: Int) {
        if (!isSessionActive(sessionId)) return
        val safeSlot = sanitizeSlot(slot)
        synchronized(cachedSurfaces) {
            cachedSurfaces[safeSlot] = null
        }
        workerPool.execute {
            if (!isSessionActive(sessionId)) return@execute
            if (nativeLoaded && gstInitialized) {
                try {
                    nativeClearSurfaceForSlot(safeSlot)
                } catch (t: Throwable) {
                    Log.e(TAG, "nativeClearSurfaceForSlot($safeSlot) failed", t)
                }
            }
        }
    }

    fun startPipeline(
        sessionId: Long,
        slot: Int,
        context: Context,
        pipelineDesc: String,
        surfaceOverride: Surface? = null,
        onResult: (Long, String?) -> Unit
    ): Long {
        if (!isSessionActive(sessionId)) return 0L
        val safeSlot = sanitizeSlot(slot)
        val opGen = nextSlotGen(safeSlot)
        val appCtx = context.applicationContext
        if (surfaceOverride != null) {
            synchronized(cachedSurfaces) {
                cachedSurfaces[safeSlot] = surfaceOverride
            }
        }

        workerPool.execute {
            if (!isSessionActive(sessionId) || (slotOpGens[safeSlot].get() and GEN_MASK) != opGen) return@execute

            val initErr = ensureInitialized(appCtx)
            if (initErr != null) {
                if (isSessionActive(sessionId) && (slotOpGens[safeSlot].get() and GEN_MASK) == opGen) {
                    onResult(opGen, initErr)
                }
                return@execute
            }

            if (!isSessionActive(sessionId) || (slotOpGens[safeSlot].get() and GEN_MASK) != opGen) return@execute

            try {
                val surf = surfaceOverride ?: synchronized(cachedSurfaces) { cachedSurfaces[safeSlot] }
                if (surf != null && surf.isValid) {
                    nativeSetSurfaceForSlot(safeSlot, surf)
                }
                val err = nativeStartPipelineForSlot(safeSlot, pipelineDesc, opGen)
                if (isSessionActive(sessionId) && (slotOpGens[safeSlot].get() and GEN_MASK) == opGen) {
                    onResult(opGen, err)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "nativeStartPipelineForSlot($safeSlot) failed", t)
                if (isSessionActive(sessionId) && (slotOpGens[safeSlot].get() and GEN_MASK) == opGen) {
                    onResult(opGen, "Pipeline error: ${t.message}")
                }
            }
        }
        return opGen
    }

    fun completeHandoff(
        sessionId: Long,
        oldSlot: Int,
        newSlot: Int,
        newExpectedGen: Long,
        realSurface: Surface,
        onDone: (Boolean) -> Unit
    ) {
        if (!isSessionActive(sessionId) || !nativeLoaded || !gstInitialized || !realSurface.isValid) {
            onDone(false)
            return
        }
        val safeOld = sanitizeSlot(oldSlot)
        val safeNew = sanitizeSlot(newSlot)
        if (safeOld == safeNew) {
            onDone(false)
            return
        }
        val oldStopGen = nextSlotGen(safeOld)
        synchronized(cachedSurfaces) {
            cachedSurfaces[safeOld] = null
            cachedSurfaces[safeNew] = realSurface
        }
        workerPool.execute {
            var ok = false
            try {
                if (isSessionActive(sessionId) &&
                    (slotOpGens[safeNew].get() and GEN_MASK) == (newExpectedGen and GEN_MASK) &&
                    realSurface.isValid
                ) {
                    ok = nativeCompleteHandoff(safeOld, oldStopGen, safeNew, newExpectedGen, realSurface)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "nativeCompleteHandoff($safeOld -> $safeNew) failed", t)
                ok = false
            }
            onDone(ok)
        }
    }

    fun swapLiveSurfaces(
        sessionId: Long,
        oldSlot: Int,
        oldExpectedGen: Long,
        oldDummySurface: Surface,
        awaitOldDetachedFrame: () -> Boolean,
        newSlot: Int,
        newExpectedGen: Long,
        realSurface: Surface,
        onDone: (Boolean) -> Unit
    ) {
        if (!isSessionActive(sessionId) || !nativeLoaded || !gstInitialized ||
            !oldDummySurface.isValid || !realSurface.isValid
        ) {
            onDone(false)
            return
        }
        val safeOld = sanitizeSlot(oldSlot)
        val safeNew = sanitizeSlot(newSlot)
        if (safeOld == safeNew) {
            onDone(false)
            return
        }
        workerPool.execute {
            var ok = false
            try {
                if (isSessionActive(sessionId) &&
                    (slotOpGens[safeNew].get() and GEN_MASK) == (newExpectedGen and GEN_MASK) &&
                    oldDummySurface.isValid &&
                    realSurface.isValid
                ) {
                    val parkedOld = nativeBindSlotSurface(
                        safeOld,
                        oldExpectedGen and GEN_MASK,
                        oldDummySurface,
                        expose = false,
                        quiescePad = true
                    )
                    if (parkedOld) {
                        synchronized(cachedSurfaces) {
                            cachedSurfaces[safeOld] = oldDummySurface
                        }
                        // Wait on ImageReader.onImageAvailable so old_slot's GL thread finishes disconnecting from SurfaceView
                        awaitOldDetachedFrame()
                    } else {
                        nativeClearSurfaceForSlot(safeOld)
                        synchronized(cachedSurfaces) {
                            cachedSurfaces[safeOld] = null
                        }
                    }

                    if (isSessionActive(sessionId) &&
                        (slotOpGens[safeNew].get() and GEN_MASK) == (newExpectedGen and GEN_MASK) &&
                        realSurface.isValid
                    ) {
                        ok = nativeBindSlotSurface(
                            safeNew,
                            newExpectedGen and GEN_MASK,
                            realSurface,
                            expose = false,
                            quiescePad = true
                        )
                        if (ok) {
                            synchronized(cachedSurfaces) {
                                cachedSurfaces[safeNew] = realSurface
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "swapLiveSurfaces($safeOld -> $safeNew) failed", t)
                ok = false
            }
            onDone(ok)
        }
    }

    fun stopPipeline(
        sessionId: Long,
        slot: Int,
        clearSurface: Boolean = false,
        onStopped: (() -> Unit)? = null
    ): Long {
        if (!isSessionActive(sessionId)) {
            onStopped?.invoke()
            return 0L
        }
        val safeSlot = sanitizeSlot(slot)
        val opGen = nextSlotGen(safeSlot)
        if (clearSurface) {
            synchronized(cachedSurfaces) {
                cachedSurfaces[safeSlot] = null
            }
        }
        workerPool.execute {
            try {
                if (nativeLoaded && gstInitialized) {
                    if (clearSurface) {
                        nativeClearSurfaceForSlot(safeSlot)
                    }
                    nativeStopPipelineForSlot(safeSlot, opGen)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "nativeStopPipelineForSlot($safeSlot) failed", t)
            } finally {
                onStopped?.invoke()
            }
        }
        return opGen
    }

    fun stopAndDetachSession(sessionId: Long, onStopped: (() -> Unit)? = null) {
        if (!isSessionActive(sessionId)) {
            onStopped?.invoke()
            return
        }
        val stopGens = LongArray(SLOT_COUNT) { slot -> nextSlotGen(slot) }
        synchronized(cachedSurfaces) {
            for (slot in 0 until SLOT_COUNT) {
                cachedSurfaces[slot] = null
            }
        }
        activeListener = null
        activeSessionId.compareAndSet(sessionId, 0L)
        workerPool.execute {
            try {
                if (nativeLoaded && gstInitialized) {
                    for (slot in 0 until SLOT_COUNT) {
                        try {
                            if (activeSessionId.get() == 0L && (slotOpGens[slot].get() and GEN_MASK) == stopGens[slot]) {
                                nativeClearSurfaceForSlot(slot)
                            }
                            nativeStopPipelineForSlot(slot, stopGens[slot])
                        } catch (t: Throwable) {
                            Log.e(TAG, "stopAndDetachSession(slot=$slot) failed", t)
                        }
                    }
                }
            } finally {
                onStopped?.invoke()
            }
        }
    }

    fun getLiveStats(sessionId: Long, slot: Int, onResult: (String?) -> Unit) {
        if (!isSessionActive(sessionId) || !nativeLoaded || !gstInitialized) return
        val safeSlot = sanitizeSlot(slot)
        workerPool.execute {
            if (!isSessionActive(sessionId) || !nativeLoaded || !gstInitialized) return@execute
            try {
                val stats = nativeGetLiveStatsForSlot(safeSlot)
                if (isSessionActive(sessionId)) {
                    onResult(stats)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "nativeGetLiveStatsForSlot($safeSlot) failed", t)
            }
        }
    }
}

package com.example.gstreamer

import android.content.Context
import android.util.Log
import android.view.Surface
import org.freedesktop.gstreamer.GStreamer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

object GStreamerBridge {
    private const val TAG = "GStreamerPlayer"

    private external fun nativeCheckGStreamerInit(): Boolean
    private external fun nativeSetSurface(surface: Surface)
    private external fun nativeClearSurface()
    private external fun nativeStartPipeline(pipelineDesc: String): String?
    private external fun nativeStopPipeline()
    private external fun nativeStartPipelineWithGen(pipelineDesc: String, gen: Long): String?
    private external fun nativeStopPipelineWithGen(gen: Long)
    private external fun nativeGetLiveStats(): String?

    // Separate cached pool so a blocked network start (e.g., unreachable tcpclientsrc) never wedges stop/switch
    private val workerPool = Executors.newCachedThreadPool()
    private val initLock = Any()

    private val sessionSeq = AtomicLong(0L)
    private val activeSessionId = AtomicLong(0L)
    private val pipelineOpGen = AtomicLong(0L)

    @Volatile
    private var nativeLoaded = false

    @Volatile
    private var gstInitialized = false

    @Volatile
    private var loadError: String? = null

    @Volatile
    private var cachedSurface: Surface? = null

    interface SessionListener {
        fun onLog(message: String, isError: Boolean)
        fun onError(message: String)
        fun onStateChanged(stateName: String)
        fun onEos()
        fun onFirstFrame()
    }

    @Volatile
    private var activeListener: SessionListener? = null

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
        val listener = activeListener
        if (isError) {
            Log.e(TAG, message)
            listener?.onLog(message, true)
            listener?.onError(message)
        } else {
            Log.i(TAG, message)
            listener?.onLog(message, false)
            if (message.contains("EOS")) {
                listener?.onEos()
            }
        }
    }

    @JvmStatic
    fun onNativeStateChanged(stateName: String) {
        Log.i(TAG, "Pipeline state: $stateName")
        activeListener?.onStateChanged(stateName)
    }

    @JvmStatic
    fun onNativeFirstFrame() {
        Log.i(TAG, "First video frame rendered")
        activeListener?.onFirstFrame()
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
            val surf = cachedSurface
            if (nativeLoaded && gstInitialized && surf != null && surf.isValid) {
                try {
                    nativeSetSurface(surf)
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed to bind cached surface", t)
                }
            }
        }
    }

    fun setSurface(sessionId: Long, surface: Surface) {
        if (!isSessionActive(sessionId)) return
        cachedSurface = surface
        workerPool.execute {
            if (!isSessionActive(sessionId)) return@execute
            if (nativeLoaded && gstInitialized && surface.isValid) {
                try {
                    nativeSetSurface(surface)
                } catch (t: Throwable) {
                    Log.e(TAG, "nativeSetSurface failed", t)
                }
            }
        }
    }

    fun clearSurface(sessionId: Long) {
        if (!isSessionActive(sessionId)) return
        cachedSurface = null
        workerPool.execute {
            if (!isSessionActive(sessionId)) return@execute
            if (nativeLoaded && gstInitialized) {
                try {
                    nativeClearSurface()
                } catch (t: Throwable) {
                    Log.e(TAG, "nativeClearSurface failed", t)
                }
            }
        }
    }

    fun startPipeline(
        sessionId: Long,
        context: Context,
        pipelineDesc: String,
        onResult: (String?) -> Unit
    ) {
        if (!isSessionActive(sessionId)) return
        val opGen = pipelineOpGen.incrementAndGet()
        val appCtx = context.applicationContext

        workerPool.execute {
            if (!isSessionActive(sessionId) || pipelineOpGen.get() != opGen) return@execute

            val initErr = ensureInitialized(appCtx)
            if (initErr != null) {
                if (isSessionActive(sessionId) && pipelineOpGen.get() == opGen) {
                    onResult(initErr)
                }
                return@execute
            }

            if (!isSessionActive(sessionId) || pipelineOpGen.get() != opGen) return@execute

            try {
                val surf = cachedSurface
                if (surf != null && surf.isValid) {
                    nativeSetSurface(surf)
                }
                val err = nativeStartPipelineWithGen(pipelineDesc, opGen)
                if (isSessionActive(sessionId) && pipelineOpGen.get() == opGen) {
                    onResult(err)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "nativeStartPipelineWithGen failed", t)
                if (isSessionActive(sessionId) && pipelineOpGen.get() == opGen) {
                    onResult("Pipeline error: ${t.message}")
                }
            }
        }
    }

    fun stopPipeline(sessionId: Long) {
        if (!isSessionActive(sessionId)) return
        val opGen = pipelineOpGen.incrementAndGet()
        workerPool.execute {
            if (nativeLoaded && gstInitialized) {
                try {
                    nativeStopPipelineWithGen(opGen)
                } catch (t: Throwable) {
                    Log.e(TAG, "nativeStopPipelineWithGen failed", t)
                }
            }
        }
    }

    fun stopAndDetachSession(sessionId: Long) {
        if (!isSessionActive(sessionId)) return
        val opGen = pipelineOpGen.incrementAndGet()
        cachedSurface = null
        activeListener = null
        activeSessionId.compareAndSet(sessionId, 0L)
        workerPool.execute {
            if (nativeLoaded && gstInitialized) {
                try {
                    if (activeSessionId.get() == 0L && pipelineOpGen.get() == opGen) {
                        nativeClearSurface()
                    }
                    nativeStopPipelineWithGen(opGen)
                } catch (t: Throwable) {
                    Log.e(TAG, "stopAndDetachSession failed", t)
                }
            }
        }
    }

    fun getLiveStats(sessionId: Long, onResult: (String?) -> Unit) {
        if (!isSessionActive(sessionId) || !nativeLoaded || !gstInitialized) return
        workerPool.execute {
            if (!isSessionActive(sessionId) || !nativeLoaded || !gstInitialized) return@execute
            try {
                val stats = nativeGetLiveStats()
                if (isSessionActive(sessionId)) {
                    onResult(stats)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "nativeGetLiveStats failed", t)
            }
        }
    }
}

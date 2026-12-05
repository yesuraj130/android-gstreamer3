package com.example.gstreamer

import android.content.Context
import android.util.Log
import android.view.Surface
import org.freedesktop.gstreamer.GStreamer
import java.util.concurrent.Executors

object GStreamerBridge {
    private const val TAG = "GStreamerPlayer"

    private external fun nativeCheckGStreamerInit(): Boolean
    private external fun nativeSetSurface(surface: Surface)
    private external fun nativeClearSurface()
    private external fun nativeStartPipeline(pipelineDesc: String): String?
    private external fun nativeStopPipeline()

    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var nativeLoaded = false

    @Volatile
    private var gstInitialized = false

    @Volatile
    private var loadError: String? = null

    @Volatile
    private var cachedSurface: Surface? = null

    @Volatile
    var onError: ((String) -> Unit)? = null

    @Volatile
    var onStateChanged: ((String) -> Unit)? = null

    @Volatile
    var onEos: (() -> Unit)? = null

    @JvmStatic
    fun onNativeMessage(message: String, isError: Boolean) {
        if (isError) {
            Log.e(TAG, message)
            onError?.invoke(message)
        } else if (message.contains("EOS")) {
            Log.i(TAG, message)
            onEos?.invoke()
        }
    }

    @JvmStatic
    fun onNativeStateChanged(stateName: String) {
        Log.i(TAG, "Pipeline state: $stateName")
        onStateChanged?.invoke(stateName)
    }

    private fun ensureInitialized(context: Context): String? {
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

    fun initAsync(context: Context) {
        val appCtx = context.applicationContext
        executor.execute {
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

    fun setSurface(surface: Surface) {
        cachedSurface = surface
        executor.execute {
            if (nativeLoaded && gstInitialized && surface.isValid) {
                try {
                    nativeSetSurface(surface)
                } catch (t: Throwable) {
                    Log.e(TAG, "nativeSetSurface failed", t)
                }
            }
        }
    }

    fun clearSurface() {
        cachedSurface = null
        executor.execute {
            if (nativeLoaded && gstInitialized) {
                try {
                    nativeClearSurface()
                } catch (t: Throwable) {
                    Log.e(TAG, "nativeClearSurface failed", t)
                }
            }
        }
    }

    fun startPipeline(context: Context, pipelineDesc: String, onResult: (String?) -> Unit) {
        val appCtx = context.applicationContext
        executor.execute {
            val initErr = ensureInitialized(appCtx)
            if (initErr != null) {
                onResult(initErr)
                return@execute
            }

            try {
                val surf = cachedSurface
                if (surf != null && surf.isValid) {
                    nativeSetSurface(surf)
                }
                val err = nativeStartPipeline(pipelineDesc)
                onResult(err)
            } catch (t: Throwable) {
                Log.e(TAG, "nativeStartPipeline failed", t)
                onResult("Pipeline error: ${t.message}")
            }
        }
    }

    fun stopPipeline() {
        executor.execute {
            if (nativeLoaded && gstInitialized) {
                try {
                    nativeStopPipeline()
                } catch (t: Throwable) {
                    Log.e(TAG, "nativeStopPipeline failed", t)
                }
            }
        }
    }
}

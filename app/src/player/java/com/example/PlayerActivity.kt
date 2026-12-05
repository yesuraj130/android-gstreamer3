package com.example

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import com.example.gstreamer.GStreamerBridge

class PlayerActivity : Activity() {

    companion object {
        const val EXTRA_PIPELINE = "extra_pipeline"
    }

    private var pipeline: String = ""
    private var started = false
    private var errorDialogShown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        CrashGuard.install(this)

        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

            pipeline = intent?.getStringExtra(EXTRA_PIPELINE)
                ?.replace("\r", " ")
                ?.replace("\n", " ")
                ?.trim()
                .orEmpty()

            if (pipeline.isEmpty()) {
                CrashGuard.showErrorDialog(this, "Playback Error", "Pipeline is empty.") {
                    finish()
                }
                return
            }

            GStreamerBridge.onError = { errMsg ->
                if (!errorDialogShown) {
                    errorDialogShown = true
                    CrashGuard.showErrorDialog(this, "GStreamer Error", errMsg) {
                        errorDialogShown = false
                    }
                }
            }

            val root = FrameLayout(this).apply {
                setBackgroundColor(Color.BLACK)
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }

            val surfaceView = SurfaceView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        try {
                            GStreamerBridge.setSurface(holder.surface)
                            if (!started) {
                                started = true
                                GStreamerBridge.startPipeline(this@PlayerActivity, pipeline) { err ->
                                    if (err != null) {
                                        CrashGuard.showErrorDialog(
                                            this@PlayerActivity,
                                            "Pipeline Start Error",
                                            err
                                        )
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            CrashGuard.showErrorDialog(this@PlayerActivity, "Surface Error", t)
                        }
                    }

                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        try {
                            GStreamerBridge.setSurface(holder.surface)
                        } catch (t: Throwable) {
                            CrashGuard.showErrorDialog(this@PlayerActivity, "Surface Update Error", t)
                        }
                    }

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        try {
                            GStreamerBridge.clearSurface()
                        } catch (_: Throwable) {
                        }
                    }
                })
            }

            root.addView(surfaceView)
            setContentView(root)
            enableFullScreenOverNotch()
        } catch (t: Throwable) {
            CrashGuard.showErrorDialog(this, "Player Startup Error", t) {
                finish()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        CrashGuard.setActiveActivity(this)
    }

    override fun onPause() {
        CrashGuard.setActiveActivity(null)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enableFullScreenOverNotch()
        }
    }

    @Suppress("DEPRECATION")
    private fun enableFullScreenOverNotch() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
                window.decorView.post {
                    try {
                        window.insetsController?.let { controller ->
                            controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                            controller.systemBarsBehavior =
                                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        }
                    } catch (_: Throwable) {
                    }
                }
            } else {
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                    )
            }
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        GStreamerBridge.onError = null
        try {
            GStreamerBridge.stopPipeline()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}

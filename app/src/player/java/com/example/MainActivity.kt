package com.example

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import com.example.gstreamer.GStreamerBridge

class MainActivity : Activity() {

    companion object {
        private const val PREFS_NAME = "gst_player_pipelines"
        private const val KEY_PREFIX = "pipeline_"
        private const val ROW_COUNT = 5
    }

    private var currentHolder: SurfaceHolder? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        GStreamerBridge.initAsync(this)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val surfaceView = SurfaceView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    currentHolder = holder
                    GStreamerBridge.setSurface(holder.surface)
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    currentHolder = holder
                    GStreamerBridge.setSurface(holder.surface)
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    if (currentHolder == holder) {
                        currentHolder = null
                    }
                    GStreamerBridge.clearSurface()
                }
            })
        }
        root.addView(surfaceView)

        val scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val rowsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        for (index in 0 until ROW_COUNT) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val editText = EditText(this).apply {
                isSingleLine = true
                hint = "Pipeline ${index + 1}"
                setText(prefs.getString("$KEY_PREFIX$index", "") ?: "")
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            }

            val startButton = Button(this).apply {
                text = "Start"
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                setOnClickListener {
                    val pipeline = editText.text.toString().trim()
                    prefs.edit().putString("$KEY_PREFIX$index", pipeline).apply()

                    if (pipeline.isEmpty()) {
                        GStreamerBridge.stopPipeline()
                    } else {
                        currentHolder?.surface?.let { surf ->
                            if (surf.isValid) {
                                GStreamerBridge.setSurface(surf)
                            }
                        }
                        GStreamerBridge.startPipeline(this@MainActivity, pipeline) { err ->
                            if (err != null) {
                                runOnUiThread {
                                    Toast.makeText(this@MainActivity, err, Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }
                }
            }

            row.addView(startButton)
            row.addView(editText)
            rowsContainer.addView(row)
        }

        scrollView.addView(rowsContainer)
        root.addView(scrollView)
        setContentView(root)
    }

    override fun onDestroy() {
        GStreamerBridge.stopPipeline()
        super.onDestroy()
    }
}

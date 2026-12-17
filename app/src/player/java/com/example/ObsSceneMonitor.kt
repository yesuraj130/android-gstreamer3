package com.example

import android.net.Uri
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class ObsSceneEvaluation(
    val sceneName: String,
    val hasMatchingRtsp: Boolean,
    val hasMatchingBrowserSource: Boolean,
    val hasOtherEnabledSources: Boolean = false,
    val matchedRtspSourceName: String? = null,
    val matchedBrowserSourceName: String? = null,
    val firstOtherSourceName: String? = null
)

class ObsSceneMonitor(
    host: String,
    port: Int,
    password: String,
    private val monitorMode: String,
    private val namedScene: String,
    mainPipeline: String,
    lowerThirdUrl: String,
    private val listener: Listener
) {
    interface Listener {
        fun onLog(message: String)
        fun onConnected()
        fun onDisconnected(reason: String)
        fun onEvaluation(evaluation: ObsSceneEvaluation)
    }

    companion object {
        private val LOCATION_REGEX = Regex(
            """(?:^|\s)location\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s]+))""",
            RegexOption.IGNORE_CASE
        )

        fun extractPipelineLocations(pipeline: String): List<String> {
            if (pipeline.isBlank()) return emptyList()
            val results = ArrayList<String>(2)
            for (match in LOCATION_REGEX.findAll(pipeline)) {
                val raw = match.groupValues[1].ifEmpty {
                    match.groupValues[2].ifEmpty { match.groupValues[3] }
                }.trim()
                if (raw.isNotEmpty()) {
                    results.add(raw)
                }
            }
            return results
        }

        fun normalizeRtspLocation(raw: String): String {
            val cleaned = raw.trim().trim('"', '\'')
            if (cleaned.isEmpty()) return ""
            return try {
                val uri = Uri.parse(cleaned)
                val scheme = uri.scheme?.lowercase(Locale.US)
                val host = uri.host?.lowercase(Locale.US)
                if (!scheme.isNullOrEmpty() && !host.isNullOrEmpty()) {
                    val userInfo = uri.userInfo.orEmpty()
                    val port = when {
                        uri.port != -1 -> uri.port
                        scheme == "rtsp" || scheme == "rtsps" -> 554
                        else -> -1
                    }
                    val path = uri.path.orEmpty().trimEnd('/')
                    val query = uri.query?.let { "?$it" }.orEmpty()
                    val authPrefix = if (userInfo.isNotEmpty()) "$userInfo@" else ""
                    val portSuffix = if (port > 0) ":$port" else ""
                    "$scheme://$authPrefix$host$portSuffix$path$query"
                } else {
                    cleaned.trimEnd('/')
                }
            } catch (_: Throwable) {
                cleaned.trimEnd('/')
            }
        }

        fun normalizeBrowserUrl(raw: String): String {
            val cleaned = raw.trim().trim('"', '\'')
            if (cleaned.isEmpty()) return ""
            return try {
                val uri = Uri.parse(cleaned)
                val scheme = uri.scheme?.lowercase(Locale.US)
                val host = uri.host?.lowercase(Locale.US)
                if (!scheme.isNullOrEmpty() && !host.isNullOrEmpty()) {
                    val rawPort = uri.port
                    val port = when {
                        rawPort == -1 -> -1
                        scheme == "http" && rawPort == 80 -> -1
                        scheme == "https" && rawPort == 443 -> -1
                        else -> rawPort
                    }
                    val path = uri.path.orEmpty().trimEnd('/')
                    val portSuffix = if (port > 0) ":$port" else ""
                    "$scheme://$host$portSuffix$path"
                } else {
                    cleaned.substringBefore('#').substringBefore('?').trimEnd('/').lowercase(Locale.US)
                }
            } catch (_: Throwable) {
                cleaned.substringBefore('#').substringBefore('?').trimEnd('/').lowercase(Locale.US)
            }
        }
    }

    private val targetRtspLocations: Set<String> = extractPipelineLocations(mainPipeline)
        .map { normalizeRtspLocation(it) }
        .filter { it.isNotEmpty() }
        .toSet()

    private val targetBrowserUrl: String = normalizeBrowserUrl(lowerThirdUrl)

    private val evalExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ObsSceneEval").apply { isDaemon = true }
    }
    private val stopped = AtomicBoolean(false)
    private val evalSeq = AtomicLong(0L)

    @Volatile
    private var trackedProgramScene: String = ""

    private val client: ObsWebSocketClient

    init {
        client = ObsWebSocketClient(
            host = host,
            port = port,
            password = password,
            listener = object : ObsWebSocketClient.Listener {
                override fun onLog(message: String) {
                    if (!stopped.get()) listener.onLog(message)
                }

                override fun onConnected() {
                    if (stopped.get()) return
                    listener.onConnected()
                    scheduleInitialSync()
                }

                override fun onDisconnected(reason: String) {
                    if (!stopped.get()) {
                        listener.onDisconnected(reason)
                    }
                }

                override fun onEvent(eventType: String, eventData: JSONObject) {
                    if (!stopped.get()) {
                        handleObsEvent(eventType, eventData)
                    }
                }
            }
        )
    }

    fun start() {
        if (stopped.get()) return
        if (monitorMode == SlotSettings.MONITOR_MODE_SCENE && namedScene.isBlank()) {
            listener.onLog("[OBS-MON] Named Scene mode selected, but scene name is blank")
            listener.onDisconnected("Monitor scene name is blank")
            return
        }
        listener.onLog(
            if (monitorMode == SlotSettings.MONITOR_MODE_SCENE) {
                "[OBS-MON] Watching named scene '$namedScene'"
            } else {
                "[OBS-MON] Watching Program output"
            }
        )
        client.start()
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        evalSeq.incrementAndGet()
        client.stop()
        evalExecutor.shutdownNow()
    }

    private fun scheduleInitialSync() {
        val seq = evalSeq.incrementAndGet()
        evalExecutor.execute {
            if (stopped.get() || seq != evalSeq.get() || !client.isConnected()) return@execute
            val targetScene = if (monitorMode == SlotSettings.MONITOR_MODE_SCENE) {
                namedScene.trim()
            } else {
                val res = client.request("GetCurrentProgramScene")
                if (!res.ok) {
                    listener.onLog("[OBS-MON] GetCurrentProgramScene failed: ${res.comment}")
                    return@execute
                }
                val current = res.data?.optString("currentProgramSceneName", "")
                    ?.ifEmpty { res.data.optString("sceneName", "") }
                    .orEmpty()
                trackedProgramScene = current
                current
            }
            if (targetScene.isNotEmpty()) {
                evaluateSceneAndNotify(targetScene, seq)
            }
        }
    }

    private fun handleObsEvent(eventType: String, eventData: JSONObject) {
        if (monitorMode == SlotSettings.MONITOR_MODE_PROGRAM) {
            when (eventType) {
                "SceneTransitionStarted" -> {
                    val toScene = eventData.optString("toSceneName", "").trim()
                    if (toScene.isNotEmpty()) {
                        trackedProgramScene = toScene
                        listener.onLog("[OBS-MON] Transition -> '$toScene'")
                        scheduleEvaluate(toScene)
                    }
                }
                "CurrentProgramSceneChanged" -> {
                    val scene = eventData.optString("sceneName", "").trim()
                    if (scene.isNotEmpty()) {
                        trackedProgramScene = scene
                        scheduleEvaluate(scene)
                    }
                }
                "SceneNameChanged" -> {
                    val oldName = eventData.optString("oldSceneName", "").trim()
                    val newName = eventData.optString("sceneName", "").trim()
                    if (oldName.isNotEmpty() && oldName == trackedProgramScene && newName.isNotEmpty()) {
                        trackedProgramScene = newName
                    }
                    trackedProgramScene.takeIf { it.isNotEmpty() }?.let { scheduleEvaluate(it) }
                }
                "SceneItemEnableStateChanged",
                "SceneItemCreated",
                "SceneItemRemoved",
                "InputSettingsChanged",
                "InputNameChanged" -> {
                    val target = trackedProgramScene.trim()
                    if (target.isNotEmpty()) {
                        scheduleEvaluate(target)
                    } else {
                        scheduleInitialSync()
                    }
                }
            }
        } else {
            when (eventType) {
                "SceneItemEnableStateChanged",
                "SceneItemCreated",
                "SceneItemRemoved",
                "InputSettingsChanged",
                "InputNameChanged",
                "SceneNameChanged" -> {
                    val target = namedScene.trim()
                    if (target.isNotEmpty()) {
                        scheduleEvaluate(target)
                    }
                }
            }
        }
    }

    private fun scheduleEvaluate(sceneName: String) {
        val cleanScene = sceneName.trim()
        if (cleanScene.isEmpty() || stopped.get()) return
        val seq = evalSeq.incrementAndGet()
        evalExecutor.execute {
            if (stopped.get() || seq != evalSeq.get() || !client.isConnected()) return@execute
            evaluateSceneAndNotify(cleanScene, seq)
        }
    }

    private fun evaluateSceneAndNotify(sceneName: String, seq: Long) {
        var matchedRtspSource: String? = null
        var matchedBrowserSource: String? = null
        var firstOtherSource: String? = null
        val visitedContainers = HashSet<String>()

        fun inspectContainer(containerName: String, isGroup: Boolean) {
            if (stopped.get() || seq != evalSeq.get() || !client.isConnected()) return
            val visitKey = (if (isGroup) "G:" else "S:") + containerName
            if (!visitedContainers.add(visitKey)) return

            val reqType = if (isGroup) "GetGroupSceneItemList" else "GetSceneItemList"
            val reqData = JSONObject().put("sceneName", containerName)
            var res = client.request(reqType, reqData)
            if (!res.ok && !isGroup) {
                // Fallback in case a named root is an OBS group
                res = client.request("GetGroupSceneItemList", reqData)
            }
            if (!res.ok) {
                listener.onLog("[OBS-MON] $reqType('$containerName') failed: ${res.comment}")
                return
            }

            val items = res.data?.optJSONArray("sceneItems") ?: return
            for (i in 0 until items.length()) {
                if (stopped.get() || seq != evalSeq.get() || !client.isConnected()) return
                val item = items.optJSONObject(i) ?: continue
                if (!item.optBoolean("sceneItemEnabled", false)) continue

                val sourceName = item.optString("sourceName", "")
                if (sourceName.isEmpty()) continue
                val itemIsGroup = item.optBoolean("isGroup", false)
                val sourceType = item.optString("sourceType", "")

                when {
                    itemIsGroup -> {
                        inspectContainer(sourceName, isGroup = true)
                    }
                    sourceType == "OBS_SOURCE_TYPE_SCENE" -> {
                        inspectContainer(sourceName, isGroup = false)
                    }
                    sourceType == "OBS_SOURCE_TYPE_INPUT" || sourceType.isEmpty() -> {
                        val settingsRes = client.request(
                            "GetInputSettings",
                            JSONObject().put("inputName", sourceName)
                        )
                        val data = if (settingsRes.ok) settingsRes.data else null
                        val inputKind = data?.optString("inputKind", item.optString("inputKind", "")) ?: ""
                        val inputSettings = data?.optJSONObject("inputSettings")
                        if (inputSettings == null) {
                            if (firstOtherSource == null) {
                                firstOtherSource = sourceName
                            }
                            continue
                        }

                        var isMatchedRtsp = false
                        var isMatchedBrowser = false

                        // Match ANY input that carries a GStreamer "pipeline" property
                        if (targetRtspLocations.isNotEmpty() && inputSettings.has("pipeline")) {
                            val gstPipeline = inputSettings.optString("pipeline", "")
                            val locs = extractPipelineLocations(gstPipeline)
                            for (loc in locs) {
                                if (normalizeRtspLocation(loc) in targetRtspLocations) {
                                    isMatchedRtsp = true
                                    if (matchedRtspSource == null) {
                                        matchedRtspSource = sourceName
                                    }
                                    break
                                }
                            }
                        }

                        // Match enabled browser_source whose normalized URL matches Lower Third URL
                        if (!isMatchedRtsp &&
                            targetBrowserUrl.isNotEmpty() &&
                            (inputKind == "browser_source" || inputKind.contains("browser", ignoreCase = true)) &&
                            inputSettings.has("url")
                        ) {
                            val browserUrl = inputSettings.optString("url", "")
                            if (normalizeBrowserUrl(browserUrl) == targetBrowserUrl) {
                                isMatchedBrowser = true
                                if (matchedBrowserSource == null) {
                                    matchedBrowserSource = sourceName
                                }
                            }
                        }

                        if (!isMatchedRtsp && !isMatchedBrowser && firstOtherSource == null) {
                            firstOtherSource = sourceName
                        }
                    }
                    else -> {
                        if (firstOtherSource == null) {
                            firstOtherSource = sourceName
                        }
                    }
                }
            }
        }

        inspectContainer(sceneName, isGroup = false)

        if (stopped.get() || seq != evalSeq.get() || !client.isConnected()) return

        val evaluation = ObsSceneEvaluation(
            sceneName = sceneName,
            hasMatchingRtsp = matchedRtspSource != null,
            hasMatchingBrowserSource = matchedBrowserSource != null,
            hasOtherEnabledSources = firstOtherSource != null,
            matchedRtspSourceName = matchedRtspSource,
            matchedBrowserSourceName = matchedBrowserSource,
            firstOtherSourceName = firstOtherSource
        )
        listener.onEvaluation(evaluation)
    }
}

package com.aystx.com.skydive

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.util.Log
import android.view.WindowManager
import com.aystx.com.BackendConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * High-accuracy, low-latency Hybrid Android Agent powered by Sarvam Token Factory (glm5.3-flash).
 *
 * Strategy:
 * 1. Accessibility Tree IDs first (UiTreeExtractor) -> zero pixel-guessing, ~300-600ms per tap.
 * 2. Vision fallback (540p JPEG screenshot) ONLY when Accessibility tree has < 3 interactive nodes.
 * 3. Native Android SpeechRecognizer + TextToSpeech for reliable hands-free voice control.
 */
internal class SarvamAgentPeer(
    private val owner: SkydiveForeground,
    private val task: String,
    private val permission: Intent,
    private var size: Pair<Int, Int>,
) : SessionPeer {

    private val config = BackendConfig(owner)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Sarvam-Agent") }
    private val captureThread = HandlerThread("Sarvam-Capture").apply { start() }
    private val captureHandler = Handler(captureThread.looper)

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile private var closed = false
    @Volatile private var busy = false

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val voiceMode = task.isEmpty()

    companion object {
        private const val TAG = "aystxSarvam"
        private const val ENDPOINT = "https://api.sarvam.ai/v2/chat/completions"
        private const val MAX_STEPS = 15
        private const val SETTLE_MS = 350L
    }

    override fun start() {
        val apiKey = config.readSarvamApiKey()
        if (apiKey.isNullOrBlank()) {
            main.post { owner.end("Sarvam API key missing") }
            return
        }
        startScreenCapture()
        if (voiceMode) {
            tts = TextToSpeech(owner) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) tts?.language = Locale.getDefault()
            }
        }
        main.post {
            owner.connected(voiceMode)
            val (w, h) = size
            owner.frame(owner.generation, SystemClock.elapsedRealtime(), w, h)
            if (voiceMode) {
                startListening()
            } else if (task.isNotBlank()) {
                runGoal(task)
            }
        }
    }

    override fun resize(next: Pair<Int, Int>) {
        if (closed || next == size) return
        size = next
        captureHandler.post {
            if (!closed) rebuildVirtualDisplay()
        }
    }

    override fun interrupt() {
        val (w, h) = size
        main.post {
            if (!closed) owner.frame(owner.generation, SystemClock.elapsedRealtime(), w, h)
        }
    }

    private fun startListening() {
        if (closed || busy) return
        main.post {
            if (closed || busy) return@post
            if (!SpeechRecognizer.isRecognitionAvailable(owner)) {
                owner.end("Speech recognition unavailable on this phone")
                return@post
            }
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(owner).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                    override fun onError(error: Int) {
                        if (!closed && !busy) main.postDelayed({ startListening() }, 600)
                    }
                    override fun onResults(results: Bundle?) {
                        val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()?.trim().orEmpty()
                        if (spoken.isNotEmpty() && !closed) {
                            runGoal(spoken)
                        } else if (!closed && !busy) {
                            main.postDelayed({ startListening() }, 400)
                        }
                    }
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                }
                startListening(intent)
            }
        }
    }

    private fun runGoal(goal: String) {
        if (closed || busy) return
        busy = true
        main.post { recognizer?.cancel() }
        worker.execute {
            try {
                executeLoop(goal)
            } catch (e: Exception) {
                Log.w(TAG, "Agent error", e)
                speak("Sorry, error: ${e.message?.take(60)}")
            } finally {
                busy = false
                if (!closed && voiceMode) main.postDelayed({ startListening() }, 700)
            }
        }
    }

    private fun executeLoop(goal: String) {
        val apiKey = config.readSarvamApiKey() ?: return
        val ax = SkydiveWindows.instance ?: return
        val wm = ax.getSystemService(WindowManager::class.java)!!
        val screen: Rect = wm.maximumWindowMetrics.bounds
        val history = mutableListOf<String>()

        for (step in 1..MAX_STEPS) {
            if (closed) return
            val snap = UiTreeExtractor.capture(ax, screen)
            val screenshotB64 = if (snap.interactiveCount < 3) captureJpegBase64() else null
            val reply = callSarvam(apiKey, goal, snap, screenshotB64, history) ?: return

            val toolCalls = reply.optJSONArray("tool_calls")
            if (toolCalls == null || toolCalls.length() == 0) {
                val text = reply.optString("content").trim()
                if (text.isNotEmpty()) speak(text)
                return
            }

            for (i in 0 until toolCalls.length()) {
                if (closed) return
                val tc = toolCalls.getJSONObject(i)
                val fn = tc.getJSONObject("function")
                val name = fn.getString("name")
                val args = runCatching { JSONObject(fn.optString("arguments", "{}")) }.getOrDefault(JSONObject())

                if (name == "done") {
                    val msg = args.optString("reply", "Done")
                    announce(msg)
                    speak(msg)
                    return
                }

                val ok = performAction(name, args, snap.boundsById, screen)
                history.add("Step $step: $name($args) -> ${if (ok) "ok" else "failed"}")
                Thread.sleep(SETTLE_MS)
            }
        }
        speak("Finished max steps.")
    }

    private fun callSarvam(
        apiKey: String,
        goal: String,
        snap: UiTreeExtractor.Snapshot,
        screenshotB64: String?,
        history: List<String>,
    ): JSONObject? {
        val (w, h) = size
        val sys = """
            You are an ultra-fast Android phone automation agent.
            ALWAYS prefer click_id(id) or type_id(id, text) using the numbered UI elements below (100% accurate).
            Only use click_xy(x, y) on the ${w}x${h} screenshot if the target is not in the UI list.
            When the user goal is complete, call done(reply) with a short spoken confirmation.
        """.trimIndent()

        val userText = buildString {
            append("Goal: ").append(goal).append("\n")
            if (history.isNotEmpty()) {
                append("Recent actions:\n").append(history.takeLast(5).joinToString("\n")).append("\n")
            }
            append("Current screen UI elements:\n").append(snap.summary)
        }

        val userContent: Any = if (screenshotB64 != null) {
            JSONArray()
                .put(JSONObject().put("type", "text").put("text", userText))
                .put(JSONObject().put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$screenshotB64")))
        } else {
            userText
        }

        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", sys))
            .put(JSONObject().put("role", "user").put("content", userContent))

        val tools = JSONArray()
            .put(toolDef("click_id", "Click a numbered UI element by its ID",
                mapOf("id" to "integer"), listOf("id")))
            .put(toolDef("type_id", "Click a text box by ID and type text into it",
                mapOf("id" to "integer", "text" to "string"), listOf("id", "text")))
            .put(toolDef("click_xy", "Fallback tap at exact (x, y) pixel coordinates on ${w}x${h} screenshot",
                mapOf("x" to "integer", "y" to "integer"), listOf("x", "y")))
            .put(toolDef("scroll", "Scroll screen: up, down, left, or right",
                mapOf("direction" to "string"), listOf("direction")))
            .put(toolDef("press_key", "Press Android key: back, home, spotlight, Enter",
                mapOf("key" to "string"), listOf("key")))
            .put(toolDef("done", "Call when the user request is completed",
                mapOf("reply" to "string"), listOf("reply")))

        val bodyJson = JSONObject()
            .put("model", config.sarvamModel)
            .put("reasoning_effort", "low")
            .put("max_tokens", 512)
            .put("messages", messages)
            .put("tools", tools)
            .put("tool_choice", "auto")

        val req = Request.Builder()
            .url(ENDPOINT)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                Log.w(TAG, "Sarvam HTTP ${resp.code}: $raw")
                announce("Sarvam error ${resp.code}")
                return null
            }
            val root = JSONObject(raw)
            return root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
        }
    }

    private fun toolDef(name: String, desc: String, props: Map<String, String>, required: List<String>): JSONObject {
        val properties = JSONObject()
        props.forEach { (k, t) -> properties.put(k, JSONObject().put("type", t)) }
        return JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", name)
                .put("description", desc)
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", properties)
                    .put("required", JSONArray(required))))
    }

    private fun performAction(name: String, args: JSONObject, boundsById: Map<Int, Rect>, screen: Rect): Boolean {
        val (w, h) = size
        fun toFrameX(screenX: Int) = (screenX.toFloat() / screen.width() * w).toInt().coerceIn(0, w - 1)
        fun toFrameY(screenY: Int) = (screenY.toFloat() / screen.height() * h).toInt().coerceIn(0, h - 1)

        return when (name) {
            "click_id" -> {
                val rect = boundsById[args.optInt("id", -1)] ?: return false
                dispatchSync("click", JSONObject()
                    .put("x", toFrameX(rect.centerX()))
                    .put("y", toFrameY(rect.centerY()))
                    .put("mouse_button", "left"))
            }
            "type_id" -> {
                val rect = boundsById[args.optInt("id", -1)] ?: return false
                val clicked = dispatchSync("click", JSONObject()
                    .put("x", toFrameX(rect.centerX()))
                    .put("y", toFrameY(rect.centerY()))
                    .put("mouse_button", "left"))
                if (!clicked) return false
                Thread.sleep(250)
                dispatchSync("type_text", JSONObject().put("text", args.optString("text")))
            }
            "click_xy" -> dispatchSync("click", JSONObject()
                .put("x", args.optInt("x"))
                .put("y", args.optInt("y"))
                .put("mouse_button", "left"))
            "scroll" -> {
                val cx = w / 2
                val cy = h / 2
                val (fx, fy, tx, ty) = when (args.optString("direction").lowercase()) {
                    "down" -> listOf(cx, (h * 0.72).toInt(), cx, (h * 0.28).toInt())
                    "up" -> listOf(cx, (h * 0.28).toInt(), cx, (h * 0.72).toInt())
                    "left" -> listOf((w * 0.8).toInt(), cy, (w * 0.2).toInt(), cy)
                    else -> listOf((w * 0.2).toInt(), cy, (w * 0.8).toInt(), cy)
                }
                dispatchSync("drag", JSONObject()
                    .put("from_x", fx).put("from_y", fy)
                    .put("to_x", tx).put("to_y", ty))
            }
            "press_key" -> {
                val k = args.optString("key")
                if (k.equals("home", ignoreCase = true)) {
                    SkydiveWindows.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) == true
                } else {
                    dispatchSync("press_key", JSONObject().put("key", k))
                }
            }
            else -> false
        }
    }

    private fun dispatchSync(method: String, params: JSONObject): Boolean {
        val latch = CountDownLatch(1)
        var result = false
        val (w, h) = size
        main.post {
            owner.observe()
            owner.frame(owner.generation, SystemClock.elapsedRealtime(), w, h)
            params.put("input_window", owner.generation)
            owner.dispatch(method, params) { ok ->
                result = ok
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
        return result
    }

    private fun announce(text: String) {
        val (w, h) = size
        main.post {
            owner.observe()
            owner.frame(owner.generation, SystemClock.elapsedRealtime(), w, h)
            owner.dispatch("skydive_label", JSONObject()
                .put("text", text)
                .put("input_window", owner.generation)) {}
        }
    }

    private fun speak(text: String) {
        if (!voiceMode || !ttsReady || closed) return
        main.post { tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "sarvam_reply") }
    }

    private fun startScreenCapture() {
        val mgr = owner.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mgr.getMediaProjection(-1, permission)?.apply {
            registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (!closed) main.post { owner.end("Screen capture stopped") }
                }
            }, captureHandler)
        }
        rebuildVirtualDisplay()
    }

    private fun rebuildVirtualDisplay() {
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        val (w, h) = size
        imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        virtualDisplay = projection?.createVirtualDisplay(
            "aystxSarvam", w, h, owner.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, imageReader!!.surface, null, captureHandler
        )
    }

    private fun captureJpegBase64(): String? {
        val reader = imageReader ?: return null
        val (w, h) = size
        val img = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return null
        return try {
            val plane = img.planes[0]
            val rowPadding = plane.rowStride - plane.pixelStride * w
            val bmp = Bitmap.createBitmap(w + rowPadding / plane.pixelStride, h, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(plane.buffer)
            val cropped = if (rowPadding > 0) Bitmap.createBitmap(bmp, 0, 0, w, h) else bmp
            val out = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, 70, out)
            if (cropped !== bmp) cropped.recycle()
            bmp.recycle()
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } finally {
            img.close()
        }
    }

    override fun close() {
        closed = true
        main.post {
            runCatching { recognizer?.destroy() }
            runCatching { tts?.stop(); tts?.shutdown() }
        }
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { projection?.stop() }
        captureThread.quitSafely()
        worker.shutdownNow()
        http.dispatcher.executorService.shutdown()
    }
}

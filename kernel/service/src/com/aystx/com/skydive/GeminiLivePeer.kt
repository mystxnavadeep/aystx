package com.aystx.com.skydive

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.aystx.com.BackendConfig
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Drop-in Gemini Live API peer for Joyride's SkydiveForeground.
 *
 * Optimizations for Joyride-like speed on a single Gemini API key:
 * 1. Event-driven 540p frame push (immediately after each tap or window change, capped at ~1 FPS).
 * 2. Context window compression (slidingWindow) to run past the 2-minute audio+video default.
 * 3. Session resumption + GoAway auto-reconnect for continuous sessions.
 * 4. Native 16kHz PCM mic streaming + 24kHz PCM playback wired to Joyride's gesture engine.
 */
internal class GeminiLivePeer(
    private val owner: SkydiveForeground,
    private val task: String,
    private val permission: Intent,
    private var size: Pair<Int, Int>,
) : SessionPeer {

    private val config = BackendConfig(owner)
    private val main = Handler(Looper.getMainLooper())
    private val captureThread = HandlerThread("GeminiLive-Capture").apply { start() }
    private val captureHandler = Handler(captureThread.looper)

    private val http = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var closed = false
    @Volatile private var ready = false
    @Volatile private var resumeHandle: String? = null

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var audioThread: Thread? = null

    private val lastFrameSentMs = AtomicLong(0L)
    private val framePending = AtomicBoolean(true)
    private val voiceMode = task.isEmpty()

    companion object {
        private const val TAG = "aystxGemini"
        private const val MIN_FRAME_INTERVAL_MS = 950L
        private const val ACTION_SETTLE_DELAY_MS = 180L
        private const val MIC_SAMPLE_RATE = 16_000
        private const val OUT_SAMPLE_RATE = 24_000
    }

    override fun start() {
        val apiKey = config.readGeminiApiKey()
        if (apiKey.isNullOrBlank()) {
            main.post { owner.end("Gemini API key missing") }
            return
        }
        startScreenCapture()
        if (voiceMode) startAudio()
        connect(apiKey, resumptionToken = null)
    }

    override fun resize(next: Pair<Int, Int>) {
        if (closed || next == size) return
        size = next
        captureHandler.post {
            if (closed) return@post
            rebuildVirtualDisplay()
            framePending.set(true)
        }
    }

    override fun interrupt() {
        // SkydiveForeground.observe() calls interrupt() on every window/screen change — push a fresh frame!
        requestFreshFrame(80L)
    }

    fun requestFreshFrame(delayMs: Long = 0L) {
        if (closed) return
        if (delayMs > 0) {
            captureHandler.postDelayed({ framePending.set(true) }, delayMs)
        } else {
            framePending.set(true)
        }
    }

    private fun connect(apiKey: String, resumptionToken: String?) {
        if (closed) return
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val request = Request.Builder().url(url).build()
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed) { webSocket.close(1000, "closed"); return }
                webSocket.send(buildSetupMessage(resumptionToken).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!closed) handleServerMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // Gemini Live BidiGenerateContent sends JSON frames as binary UTF-8 ByteStrings.
                if (!closed) handleServerMessage(bytes.utf8())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val detail = response?.code?.let { "HTTP $it" } ?: t.message.orEmpty()
                Log.w(TAG, "WebSocket failure: $detail", t)
                if (!closed) main.post { owner.end("Gemini Live failed: $detail") }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.w(TAG, "WebSocket closing: $code $reason")
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.w(TAG, "WebSocket closed: $code $reason")
                if (!closed && reason != "resuming") {
                    val msg = if (reason.isNotBlank()) "Gemini closed ($code): $reason" else "Gemini Live ended ($code)"
                    main.post { owner.end(msg) }
                }
            }
        })
    }

    private fun buildSetupMessage(resumptionToken: String?): JSONObject {
        val (w, h) = size
        val systemPrompt = """
            You are aystx, an ultra-fast Android screen-control assistant.
            The phone screen video stream is ${w}x${h} pixels.
            Use the provided tools (click, drag, type_text, press_key, announce) to operate the phone accurately.
            Keep voice replies short and natural. Prefer direct taps and minimal steps.
        """.trimIndent()

        val tools = JSONArray().put(
            JSONObject().put("functionDeclarations", JSONArray()
                .put(fnDecl("click", "Tap or long-press at pixel coordinates (x, y) on the ${w}x${h} screen",
                    mapOf("x" to "INTEGER", "y" to "INTEGER", "long_press" to "BOOLEAN"),
                    listOf("x", "y")))
                .put(fnDecl("drag", "Swipe or drag from (from_x, from_y) to (to_x, to_y)",
                    mapOf("from_x" to "INTEGER", "from_y" to "INTEGER", "to_x" to "INTEGER", "to_y" to "INTEGER"),
                    listOf("from_x", "from_y", "to_x", "to_y")))
                .put(fnDecl("type_text", "Type text into the currently focused input field",
                    mapOf("text" to "STRING"), listOf("text")))
                .put(fnDecl("press_key", "Press a navigation or editor key (e.g. back, spotlight, Enter, BackSpace)",
                    mapOf("key" to "STRING"), listOf("key")))
                .put(fnDecl("announce", "Show a short status banner on screen",
                    mapOf("text" to "STRING"), listOf("text")))
            )
        )

        val setup = JSONObject()
            .put("model", config.geminiModel.let { if (it.startsWith("models/")) it else "models/$it" })
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put(if (voiceMode) "AUDIO" else "TEXT")))
            .put("systemInstruction", JSONObject()
                .put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("tools", tools)
            .put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
            .put("sessionResumption", JSONObject().apply {
                if (!resumptionToken.isNullOrBlank()) put("handle", resumptionToken)
            })

        return JSONObject().put("setup", setup)
    }

    private fun fnDecl(name: String, desc: String, props: Map<String, String>, required: List<String>): JSONObject {
        val properties = JSONObject()
        props.forEach { (k, type) -> properties.put(k, JSONObject().put("type", type)) }
        return JSONObject()
            .put("name", name)
            .put("description", desc)
            .put("parameters", JSONObject()
                .put("type", "OBJECT")
                .put("properties", properties)
                .put("required", JSONArray(required)))
    }

    private fun handleServerMessage(raw: String) {
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return

        if (msg.has("setupComplete")) {
            ready = true
            main.post { owner.connected(voiceMode) }
            requestFreshFrame()
            if (!voiceMode && task.isNotBlank()) sendInitialTask(task)
            return
        }

        msg.optJSONObject("sessionResumptionUpdate")?.let { update ->
            val handle = update.optString("newHandle")
            if (handle.isNotBlank()) resumeHandle = handle
        }

        if (msg.has("goAway")) {
            val apiKey = config.readGeminiApiKey() ?: return
            val oldWs = ws
            ready = false
            connect(apiKey, resumeHandle)
            oldWs?.close(1000, "resuming")
            return
        }

        msg.optJSONObject("serverContent")?.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                if (inline.optString("mimeType").startsWith("audio/pcm")) {
                    val pcm = Base64.decode(inline.optString("data"), Base64.DEFAULT)
                    audioTrack?.write(pcm, 0, pcm.size)
                }
            }
        }

        msg.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (i in 0 until calls.length()) {
                val call = calls.optJSONObject(i) ?: continue
                executeToolCall(
                    callId = call.optString("id"),
                    name = call.optString("name"),
                    args = call.optJSONObject("args") ?: JSONObject()
                )
            }
        }
    }

    private fun executeToolCall(callId: String, name: String, args: JSONObject) {
        val method = if (name == "announce") "skydive_label" else name
        val params = JSONObject(args.toString()).apply {
            if (name == "click") {
                put("mouse_button", if (args.optBoolean("long_press", false)) "right" else "left")
            }
        }
        main.post {
            params.put("input_window", owner.generation)
            owner.dispatch(method, params) { ok ->
                requestFreshFrame(ACTION_SETTLE_DELAY_MS)
                sendToolResponse(callId, name, ok)
            }
        }
    }

    private fun sendToolResponse(callId: String, name: String, ok: Boolean) {
        val response = JSONObject().put(
            "toolResponse",
            JSONObject().put(
                "functionResponses",
                JSONArray().put(
                    JSONObject()
                        .put("id", callId)
                        .put("name", name)
                        .put("response", JSONObject().put("ok", ok))
                )
            )
        )
        ws?.send(response.toString())
    }

    private fun sendInitialTask(text: String) {
        val payload = JSONObject().put(
            "clientContent",
            JSONObject()
                .put("turns", JSONArray().put(
                    JSONObject().put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", text)))
                ))
                .put("turnComplete", true)
        )
        ws?.send(payload.toString())
    }

    private fun startScreenCapture() {
        val mgr = owner.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mgr.getMediaProjection(-1, permission)?.apply {
            // Mandatory on Android 14+ before createVirtualDisplay()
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
        imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ reader ->
                val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    if (!ready || closed) return@setOnImageAvailableListener
                    val now = SystemClock.elapsedRealtime()
                    val elapsed = now - lastFrameSentMs.get()
                    if (!framePending.get() || elapsed < MIN_FRAME_INTERVAL_MS) return@setOnImageAvailableListener

                    framePending.set(false)
                    lastFrameSentMs.set(now)

                    val plane = img.planes[0]
                    val rowPadding = plane.rowStride - plane.pixelStride * w
                    val bitmap = Bitmap.createBitmap(
                        w + rowPadding / plane.pixelStride, h, Bitmap.Config.ARGB_8888
                    )
                    bitmap.copyPixelsFromBuffer(plane.buffer)
                    val cropped = if (rowPadding > 0) Bitmap.createBitmap(bitmap, 0, 0, w, h) else bitmap
                    val out = ByteArrayOutputStream()
                    cropped.compress(Bitmap.CompressFormat.JPEG, 70, out)
                    if (cropped !== bitmap) cropped.recycle()
                    bitmap.recycle()

                    val epoch = owner.generation
                    main.post { owner.frame(epoch, now, w, h) }
                    val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                    sendRealtimeChunk("image/jpeg", b64)
                } finally {
                    img.close()
                }
            }, captureHandler)
        }
        virtualDisplay = projection?.createVirtualDisplay(
            "aystxGemini", w, h, owner.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, imageReader!!.surface, null, captureHandler
        )
    }

    @SuppressLint("MissingPermission")
    private fun startAudio() {
        val minIn = AudioRecord.getMinBufferSize(
            MIC_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MIC_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minIn, 3200)
        ).apply { startRecording() }

        val minOut = AudioTrack.getMinBufferSize(
            OUT_SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(OUT_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minOut, 4800))
            .build().apply { play() }

        audioThread = Thread({
            val buf = ByteArray(3200)
            while (!closed) {
                val n = audioRecord?.read(buf, 0, buf.size) ?: break
                if (n > 0 && ready) {
                    val b64 = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                    sendRealtimeChunk("audio/pcm;rate=$MIC_SAMPLE_RATE", b64)
                }
            }
        }, "GeminiLive-Mic").apply { start() }
    }

    private fun sendRealtimeChunk(mimeType: String, base64Data: String) {
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "mediaChunks",
                JSONArray().put(
                    JSONObject().put("mimeType", mimeType).put("data", base64Data)
                )
            )
        )
        ws?.send(msg.toString())
    }

    override fun close() {
        closed = true
        ready = false
        ws?.close(1000, "stopped")
        ws = null
        runCatching { audioRecord?.stop(); audioRecord?.release() }
        runCatching { audioTrack?.stop(); audioTrack?.release() }
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { projection?.stop() }
        captureThread.quitSafely()
        http.dispatcher.executorService.shutdown()
    }
}

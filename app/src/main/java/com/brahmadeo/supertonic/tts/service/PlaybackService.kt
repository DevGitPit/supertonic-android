@file:Suppress("DEPRECATION")
package com.brahmadeo.supertonic.tts.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Build
import android.os.IBinder
import android.os.RemoteCallbackList
import android.os.RemoteException
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.brahmadeo.supertonic.tts.R
import com.brahmadeo.supertonic.tts.SupertonicTTS
import com.brahmadeo.supertonic.tts.utils.QueueItem
import com.brahmadeo.supertonic.tts.utils.QueueManager
import com.brahmadeo.supertonic.tts.utils.TextNormalizer
import com.brahmadeo.supertonic.tts.utils.WavUtils
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import org.readium.r2.shared.publication.services.positions
import kotlin.time.Duration.Companion.milliseconds
import androidx.core.graphics.scale
import androidx.core.graphics.createBitmap
import androidx.core.content.edit

class PlaybackService : Service(), SupertonicTTS.ProgressListener, AudioManager.OnAudioFocusChangeListener {

    private val binder = object : IPlaybackService.Stub() {
        override fun synthesizeAndPlay(text: String, lang: String, stylePath: String, speed: Float, steps: Int, startIndex: Int) {
            this@PlaybackService.synthesizeAndPlay(text, lang, stylePath, speed, steps, startIndex)
        }

        override fun addToQueue(text: String, lang: String, stylePath: String, speed: Float, steps: Int, startIndex: Int) {
            this@PlaybackService.addToQueue(text, lang, stylePath, speed, steps, startIndex)
        }

        override fun play() {
            this@PlaybackService.play()
        }

        override fun pause() {
            this@PlaybackService.pause()
        }

        override fun stop() {
            this@PlaybackService.stopServicePlayback()
        }

        override fun isServiceActive(): Boolean {
            return this@PlaybackService.isServiceActive()
        }

        override fun setListener(listener: IPlaybackListener?) {
            this@PlaybackService.setListener(listener)
        }

        override fun removeListener(listener: IPlaybackListener?) {
            this@PlaybackService.removeListener(listener)
        }

        override fun exportAudio(text: String, lang: String, stylePath: String, speed: Float, steps: Int, outputPath: String) {
            this@PlaybackService.exportAudio(text, lang, stylePath, speed, steps, File(outputPath))
        }

        override fun getCurrentIndex(): Int {
            return currentSentenceIndex
        }

        override fun setSleepTimer(minutes: Int) {
            serviceScope.launch {
                this@PlaybackService.setSleepTimer(minutes)
            }
        }

        override fun getSleepTimerSeconds(): Int {
            return sleepTimerSecondsRemaining
        }

        override fun setSpeed(speed: Float) {
            this@PlaybackService.setPlaybackSpeed(speed)
        }

        override fun getSpeed(): Float {
            return this@PlaybackService.getPlaybackSpeed()
        }
    }

    private val listeners = RemoteCallbackList<IPlaybackListener>()

    fun setListener(listener: IPlaybackListener?) {
        if (listener != null) {
            listeners.register(listener)
            try {
                listener.onStateChanged(isPlaying, audioTrack != null || isSynthesizing, isSynthesizing)
                listener.onProgress(currentSentenceIndex, -1)
                listener.onTransitioningChanged(isTransitioningChapter)
                listener.onSleepTimerUpdated(sleepTimerSecondsRemaining)
                listener.onSpeedChanged(playbackSpeed)
            } catch (_: RemoteException) {}
        }
    }

    fun removeListener(listener: IPlaybackListener?) {
        if (listener != null) {
            listeners.unregister(listener)
        }
    }

    private fun notifyListenerSleepTimer(seconds: Int) {
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try {
                listeners.getBroadcastItem(i).onSleepTimerUpdated(seconds)
            } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    private fun notifyListenerSpeedChanged(speed: Float) {
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try {
                listeners.getBroadcastItem(i).onSpeedChanged(speed)
            } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    private lateinit var mediaSession: MediaSessionCompat
    private var audioTrack: AudioTrack? = null
    private var lastTrackRate: Int = -1
    @Volatile private var isPlaying = false
    @Volatile private var isSynthesizing = false
    private val textNormalizer = TextNormalizer()
    private val ebookParser by lazy { com.brahmadeo.supertonic.tts.utils.EbookParser(this) }
    private var resumeOnFocusGain = false
    @Volatile private var isTransitioningChapter = false
    @Volatile private var sleepTimerSecondsRemaining = 0
    @Volatile private var playbackSpeed: Float = 1.1f

    fun getPlaybackSpeed(): Float = playbackSpeed

    fun setPlaybackSpeed(speed: Float) {
        val clamped = com.brahmadeo.supertonic.tts.utils.PlaybackSpeedUtils.clampPlaybackSpeed(speed)
        playbackSpeed = clamped
        getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit {
            putFloat("last_speed", clamped)
            putFloat("speed", clamped)
        }
        synchronized(this) {
            audioTrack?.let { track ->
                if (track.state == AudioTrack.STATE_INITIALIZED) {
                    try {
                        val params = track.playbackParams
                        params.speed = clamped
                        track.playbackParams = params
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to update AudioTrack speed", e)
                    }
                }
            }
        }
        notifyListenerSpeedChanged(clamped)
    }
    
    private val serviceScope = CoroutineScope(Dispatchers.Main + Job())
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    
    private lateinit var audioManager: AudioManager
    private var focusRequest: AudioFocusRequest? = null

    private val attributionContext: Context by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            createAttributionContext("supertonic_playback")
        } else {
            this
        }
    }

    private data class PlaybackItem(val index: Int, val data: ByteArray) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false

            other as PlaybackItem

            if (index != other.index) return false
            if (!data.contentEquals(other.data)) return false

            return true
        }

        override fun hashCode(): Int {
            var result = index
            result = 31 * result + data.contentHashCode()
            return result
        }
    }

    @Volatile private var currentSentenceIndex: Int = -1

    // --- Perf instrumentation (logcat tag SupertonicPerf) ---
    private var perfJob: Job? = null
    private val perfProducedFrames = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * Marks a user action (start/jump/resume) and polls the AudioTrack until its
     * playback head moves, then logs TTFA = time until audio is actually audible.
     */
    private fun perfMarkStart(kind: String) {
        val t0 = android.os.SystemClock.elapsedRealtime()
        val oldTrack = audioTrack
        val isResume = kind.startsWith("resume")
        val baseHead = if (isResume) (try { oldTrack?.playbackHeadPosition ?: 0 } catch (_: Exception) { 0 }) else 0
        Log.i(SupertonicTTS.PERF_TAG, "tap kind=$kind t=$t0 speed=$playbackSpeed")
        perfJob?.cancel()
        perfJob = serviceScope.launch(Dispatchers.Default) {
            val deadline = t0 + 60_000L
            while (isActive && android.os.SystemClock.elapsedRealtime() < deadline) {
                val t = audioTrack
                val head = try { t?.playbackHeadPosition ?: 0 } catch (_: Exception) { 0 }
                if (t != null && (isResume || t !== oldTrack) && head > baseHead) {
                    Log.i(SupertonicTTS.PERF_TAG, "TTFA kind=$kind ms=${android.os.SystemClock.elapsedRealtime() - t0} speed=$playbackSpeed")
                    return@launch
                }
                delay(5L)
            }
            if (isActive) Log.w(SupertonicTTS.PERF_TAG, "TTFA kind=$kind timeout")
        }
    }

    // Recent synthesis cost, as a decayed average of ms per "weighted char" (chars + a fixed
    // per-call overhead). Long pieces dominate, which keeps the estimate stable.
    private val synthCostLock = Any()
    private var synthMsSum = 0.0
    private var synthWeightSum = 0.0
    private var synthCostModel: String? = null
    // Measured on v3: ~0.4 s fixed cost per call at ~22 ms per char.
    private val SYNTH_OVERHEAD_CHARS = 20.0

    private fun recordSynthCost(synthMs: Long, chars: Int) {
        if (synthMs <= 0 || chars <= 0) return
        val model = SupertonicTTS.currentModelKey()
        synchronized(synthCostLock) {
            if (model != synthCostModel) {
                // v3 is about three times slower than v1, so never mix their costs.
                synthCostModel = model
                synthMsSum = 0.0
                synthWeightSum = 0.0
            }
            // Short pieces have a noisy, high per-char cost; use them only until a longer one is seen.
            if (chars < 30 && synthWeightSum > 0) return
            synthMsSum = synthMsSum * 0.8 + synthMs
            synthWeightSum = synthWeightSum * 0.8 + (SYNTH_OVERHEAD_CHARS + chars)
        }
    }

    /** Estimated synthesis time for a text of [chars] characters, or null without history for this model. */
    private fun estimateSynthMs(chars: Int): Double? = synchronized(synthCostLock) {
        if (synthWeightSum <= 0 || synthCostModel != SupertonicTTS.currentModelKey()) null
        else synthMsSum / synthWeightSum * (SYNTH_OVERHEAD_CHARS + chars)
    }

    /** True if the queued audio would probably run out while a text of [chars] is synthesized in one go. */
    private fun wouldRunDry(chars: Int, rate: Int): Boolean {
        val estimate = estimateSynthMs(chars) ?: return true
        return bufferedSeconds(rate) * 1000 < estimate * 1.3
    }

    /**
     * How long to hold playback after the first progressive piece, so it does not run dry while
     * the next piece is synthesized. Audio is synthesized at 1.0x and sped up by the AudioTrack,
     * so the first piece plays for audioMs / playbackSpeed.
     */
    private fun startHoldFor(nextLen: Int, firstAudioMs: Long): Long {
        val speed = playbackSpeed.coerceAtLeast(0.5f)
        val estNextMs = (estimateSynthMs(nextLen) ?: return 0L) * 1.05
        val playsMs = (firstAudioMs + PIECE_SILENCE_SEC * 1000) / speed
        return (estNextMs - playsMs).toLong().coerceIn(0L, 3000L)
    }

    private fun perfLogItem(index: Int, piece: Int, synthStartMs: Long, data: ByteArray?, steps: Int, chars: Int) {
        val synthMs = android.os.SystemClock.elapsedRealtime() - synthStartMs
        val rate = SupertonicTTS.getAudioSampleRate().coerceAtLeast(1)
        val frames = (data?.size ?: 0) / 2
        val producedBefore = perfProducedFrames.getAndAdd(frames.toLong())
        val track = audioTrack
        val head = try { track?.playbackHeadPosition?.toLong() ?: 0L } catch (_: Exception) { 0L }
        val underruns = try { track?.underrunCount ?: 0 } catch (_: Exception) { 0 }
        val audioMs = frames * 1000L / rate
        val bufferS = (producedBefore - head).coerceAtLeast(0L).toFloat() / rate
        val rtf = if (synthMs > 0) audioMs.toFloat() / synthMs else 0f
        if (frames > 0) recordSynthCost(synthMs, chars)
        Log.i(
            SupertonicTTS.PERF_TAG,
            "item idx=$index piece=$piece chars=$chars steps=$steps synth_ms=$synthMs audio_ms=$audioMs " +
                "rtf=${"%.2f".format(java.util.Locale.US, rtf)} buffer_s=${"%.2f".format(java.util.Locale.US, bufferS)} " +
                "speed=$playbackSpeed underruns=$underruns"
        )
    }
    private var cachedBookPath: String? = null

    companion object {
        const val CHANNEL_ID = "supertonic_playback"
        const val NOTIFICATION_ID = 1
        const val TAG = "PlaybackService"
        const val VOLUME_BOOST_FACTOR = 2.5f
        const val AUDIO_WRITE_CHUNK_SIZE = 8192
        /** Max piece length (bytes) when splitting the first item into whole sentences. */
        const val PROGRESSIVE_MAX_LEN = 100
        /** Silence between progressive pieces, matching the native call() (0.1 s). */
        const val PIECE_SILENCE_SEC = 0.1f
        /** A pause longer than this falls back to a full stop (releases track, focus, wakelock). */
        const val MAX_PAUSE_MS = 10 * 60 * 1000L
        const val ACTION_NOTIF_PAUSE = "com.brahmadeo.supertonic.tts.action.PAUSE"
        const val ACTION_NOTIF_PLAY = "com.brahmadeo.supertonic.tts.action.PLAY"
        const val ACTION_NOTIF_STOP = "com.brahmadeo.supertonic.tts.action.STOP"
    }

    private var pauseTimeoutJob: Job? = null

    /** Model version implied by a style path (same rule as synthesizeAndPlay). */
    private fun modelVersionFor(stylePath: String, lang: String): String = when {
        stylePath.contains("/v3/") || stylePath.contains("${File.separator}v3${File.separator}") -> "v3"
        stylePath.contains("/v2/") || stylePath.contains("${File.separator}v2${File.separator}") -> "v2"
        stylePath.contains("/v1/") || stylePath.contains("${File.separator}v1${File.separator}") -> "v1"
        else -> {
            val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
            val preferredEngine = prefs.getString("preferred_model_engine", "default") ?: "default"
            com.brahmadeo.supertonic.tts.utils.AssetManager.resolveModelVersion(preferredEngine, lang)
        }
    }

    /** Audio queued but not yet heard, in real-time seconds (for the thermal governor). */
    private fun bufferedSeconds(rate: Int): Float {
        val head = try { audioTrack?.playbackHeadPosition?.toLong() ?: 0L } catch (_: Exception) { 0L }
        val frames = (perfProducedFrames.get() - head).coerceAtLeast(0L)
        return frames.toFloat() / rate.coerceAtLeast(1) / playbackSpeed.coerceAtLeast(0.1f)
    }

    /**
     * While the current item plays out, synthesize the first piece of the next queue
     * item into PcmCache so the queue transition starts without waiting for inference.
     */
    private fun prefetchNextQueueItem(currentStylePath: String, currentLang: String) {
        val next = QueueManager.peek() ?: return
        if (modelVersionFor(next.stylePath, next.lang) != modelVersionFor(currentStylePath, currentLang)) return
        val nextSentences = textNormalizer.splitIntoSentences(next.text, next.lang)
        if (nextSentences.isEmpty()) return
        val idx = if (next.startIndex in nextSentences.indices) next.startIndex else 0
        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        val isAdvancedEnabled = prefs.getBoolean("is_advanced_normalization", false)
        val sibilanceMode = prefs.getInt("sibilance_reduction_mode", 1)
        val normalized = textNormalizer.normalize(nextSentences[idx], next.lang, isAdvancedEnabled)
        val first = if (isProgressiveLang(next.lang)) {
            SupertonicTTS.chunkTextMax(normalized, next.lang, PROGRESSIVE_MAX_LEN).first()
        } else normalized
        val key = com.brahmadeo.supertonic.tts.utils.PcmCache.key(
            SupertonicTTS.currentModelKey(), first, next.lang, next.stylePath, next.steps, sibilanceMode, VOLUME_BOOST_FACTOR
        )
        if (com.brahmadeo.supertonic.tts.utils.PcmCache.get(key) != null) return
        val t0 = android.os.SystemClock.elapsedRealtime()
        val data = SupertonicTTS.generateAudio(
            first, next.lang, next.stylePath, 1.0f, 0.0f, next.steps, VOLUME_BOOST_FACTOR, null, sibilanceMode
        )
        if (data != null && data.isNotEmpty()) {
            com.brahmadeo.supertonic.tts.utils.PcmCache.put(key, data)
            Log.i(SupertonicTTS.PERF_TAG, "prefetch queue_next chars=${first.length} synth_ms=${android.os.SystemClock.elapsedRealtime() - t0}")
        }
    }

    private fun isProgressiveLang(lang: String): Boolean {
        val l = lang.lowercase()
        return !(l.startsWith("ko") || l.startsWith("ja") || l.startsWith("zh"))
    }

    override fun onBind(intent: Intent): IBinder {
        return binder
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        com.brahmadeo.supertonic.tts.utils.LexiconManager.load(this)
        QueueManager.initialize(this)

        audioManager = attributionContext.getSystemService(AUDIO_SERVICE) as AudioManager
        val powerManager = attributionContext.getSystemService(POWER_SERVICE) as android.os.PowerManager
        wakeLock = powerManager.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Supertonic:PlaybackWakeLock").apply {
            setReferenceCounted(false)
        }
        
        mediaSession = MediaSessionCompat(attributionContext, "SupertonicMediaSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() { this@PlaybackService.play() }
                override fun onPause() { this@PlaybackService.pause() }
                override fun onStop() { this@PlaybackService.stopServicePlayback() }
            })
            isActive = true
        }

        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        val rawSpeed = prefs.getFloat("last_speed", prefs.getFloat("speed", 1.1f))
        val validatedSpeed = if (rawSpeed.isNaN()) 1.1f else rawSpeed
        playbackSpeed = com.brahmadeo.supertonic.tts.utils.PlaybackSpeedUtils.clampPlaybackSpeed(validatedSpeed)
        val savedLang = prefs.getString("selected_lang", "en") ?: "en"
        val preferredEngine = prefs.getString("preferred_model_engine", "default") ?: "default"
        val modelVersion = com.brahmadeo.supertonic.tts.utils.AssetManager.resolveModelVersion(preferredEngine, savedLang)
        if (com.brahmadeo.supertonic.tts.utils.AssetManager.isVersionReady(this, modelVersion)) {
            val modelPath = File(filesDir, "$modelVersion/onnx").absolutePath
            val libPath = applicationInfo.nativeLibraryDir + "/libonnxruntime.so"
            serviceScope.launch(Dispatchers.IO) {
                if (!SupertonicTTS.isInitialized(modelPath)) {
                    SupertonicTTS.initialize(modelPath, libPath)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP_PLAYBACK") {
            stopServicePlayback() // also ends the synthesis job
        } else if (intent?.action == ACTION_NOTIF_PAUSE) {
            pause()
        } else if (intent?.action == ACTION_NOTIF_PLAY) {
            play()
        } else if (intent?.action == ACTION_NOTIF_STOP) {
            stopServicePlayback()
        } else if (intent?.action == "RESET_ENGINE") {
            // Stop playback properly first, which cancels native synthesis
            stopServicePlayback()
            
            // Perform initialization off the main thread if needed
            serviceScope.launch(Dispatchers.IO) {
                val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
                val savedLang = prefs.getString("selected_lang", "en") ?: "en"
                val preferredEngine = prefs.getString("preferred_model_engine", "default") ?: "default"
                val modelVersion = com.brahmadeo.supertonic.tts.utils.AssetManager.resolveModelVersion(preferredEngine, savedLang)
                // Engine/model may have changed: drop cached audio (after the stop above was issued).
                com.brahmadeo.supertonic.tts.utils.PcmCache.clear()
                if (com.brahmadeo.supertonic.tts.utils.AssetManager.isVersionReady(this@PlaybackService, modelVersion)) {
                    val modelPath = File(filesDir, "$modelVersion/onnx").absolutePath
                    val libPath = applicationInfo.nativeLibraryDir + "/libonnxruntime.so"
                    if (!SupertonicTTS.isInitialized(modelPath)) {
                        SupertonicTTS.initialize(modelPath, libPath)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    fun isServiceActive(): Boolean {
        return isPlaying || isSynthesizing
    }

    fun addToQueue(text: String, lang: String, stylePath: String, speed: Float, steps: Int, startIndex: Int) {
        QueueManager.add(QueueItem(
            text = text,
            lang = lang,
            stylePath = stylePath,
            speed = speed,
            steps = steps,
            startIndex = startIndex
        ))
    }

    private var synthesisJob: Job? = null
    private var loadChapterJob: Job? = null

    fun synthesizeAndPlay(text: String, lang: String, stylePath: String, speed: Float, steps: Int, startIndex: Int = 0) {
        perfMarkStart("start idx=$startIndex")
        val clampedSpeed = com.brahmadeo.supertonic.tts.utils.PlaybackSpeedUtils.clampPlaybackSpeed(speed)
        playbackSpeed = clampedSpeed
        getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit {
            putFloat("last_speed", clampedSpeed)
        }
        serviceScope.launch {
            if (synthesisJob?.isActive == true) {
                SupertonicTTS.setCancelled(true)
                synthesisJob?.cancelAndJoin()
            }
            
            stopPlayback(removeNotification = false)
            
            val sentences = textNormalizer.splitIntoSentences(text, lang)
            val totalSentences = sentences.size
            val validStartIndex = if (startIndex in 0 until totalSentences) startIndex else 0
            
            isSynthesizing = true
            isPlaying = true
            SupertonicTTS.setCancelled(false) 
            
            updatePlaybackState(PlaybackStateCompat.STATE_BUFFERING)
            startForegroundService(getString(R.string.notif_synthesizing), false)
            notifyListenerState(isPlaying)
            
            // Immediate progress update to clear stale UI state
            currentSentenceIndex = validStartIndex
            notifyListenerProgress(validStartIndex, totalSentences)
            
            wakeLock?.acquire(10 * 60 * 1000L)
            
            if (!requestAudioFocus()) {
                Log.w(TAG, "Audio Focus denied")
            }

            synthesisJob = launch(Dispatchers.IO) {
                val modelVersion = modelVersionFor(stylePath, lang)
                val modelPath = File(filesDir, "$modelVersion/onnx").absolutePath
                val libPath = applicationInfo.nativeLibraryDir + "/libonnxruntime.so"
                if (!SupertonicTTS.isInitialized(modelPath)) {
                    Log.i(TAG, "Reinitializing engine for $modelVersion at $modelPath")
                    SupertonicTTS.initialize(modelPath, libPath)
                }

                // Channel size 10 to allow producer to stay ahead
                val channel = kotlinx.coroutines.channels.Channel<PlaybackItem>(10)
                val preBufferComplete = CompletableDeferred<Unit>()
                // Start playback at the first ready piece. LowEnd SoCs (R may be < 1) keep one
                // extra piece buffered to avoid a gap between progressive pieces.
                val preBufferTarget = if (SupertonicTTS.getSoC() == 0) 2 else 1
                val rate = SupertonicTTS.getAudioSampleRate()
                val pieceSilence = ByteArray(((rate * PIECE_SILENCE_SEC).toInt()) * 2)

                perfProducedFrames.set(0L)

                // Producer
                val producer = launch {
                    var producedCount = 0
                    // Extra wait before playback starts, so a short first piece does not run dry
                    // while the next (longer) piece is still being synthesized. Any later emit
                    // starts playback at once, so this never delays more than needed.
                    var startHoldMs = 0L
                    fun holdForNextItem(index: Int, audio: ByteArray) {
                        if (producedCount > 0 || index + 1 >= totalSentences) return
                        // A short first item (e.g. a title): the next one is split if needed, but
                        // never inside a sentence, so its first piece can still be long.
                        val nextLang = lang
                        val next = sentences[index + 1]
                        val nextPiece = if (isProgressiveLang(nextLang)) {
                            SupertonicTTS.chunkTextMax(next, nextLang, PROGRESSIVE_MAX_LEN).first()
                        } else next
                        startHoldMs = startHoldFor(
                            nextPiece.length,
                            (audio.size / 2) * 1000L / rate.coerceAtLeast(1)
                        )
                    }
                    suspend fun emit(item: PlaybackItem) {
                        channel.send(item)
                        producedCount++
                        if (producedCount >= preBufferTarget && !preBufferComplete.isCompleted) {
                            val hold = startHoldMs
                            startHoldMs = 0L
                            if (hold > 0L && producedCount == 1) {
                                Log.i(SupertonicTTS.PERF_TAG, "start_hold ms=$hold")
                                launch { delay(hold); preBufferComplete.complete(Unit) }
                            } else {
                                preBufferComplete.complete(Unit)
                            }
                        }
                    }

                    for (index in validStartIndex until totalSentences) {
                        if (SupertonicTTS.isCancelled() || !isActive) break
                        
                        while (!isPlaying && isSynthesizing && isActive) {
                            delay(100.milliseconds)
                        }
                        if (SupertonicTTS.isCancelled() || !isActive || !isSynthesizing) break

                        val sentence = sentences[index]
                        val sentenceLang = lang // Strict enforcement as per requirement
                        
                        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
                        val isAdvancedEnabled = prefs.getBoolean("is_advanced_normalization", false)
                        val sibilanceMode = prefs.getInt("sibilance_reduction_mode", 1)
                        val normalizedText = textNormalizer.normalize(sentence, sentenceLang, isAdvancedEnabled)

                        val cacheKey = com.brahmadeo.supertonic.tts.utils.PcmCache.key(
                            SupertonicTTS.currentModelKey(), normalizedText, sentenceLang, stylePath,
                            steps, sibilanceMode, VOLUME_BOOST_FACTOR
                        )
                        val cached = com.brahmadeo.supertonic.tts.utils.PcmCache.get(cacheKey)
                        if (cached != null) {
                            Log.i(SupertonicTTS.PERF_TAG, "item idx=$index cache_hit audio_ms=${cached.size / 2 * 1000L / rate.coerceAtLeast(1)}")
                            perfProducedFrames.addAndGet((cached.size / 2).toLong())
                            holdForNextItem(index, cached)
                            emit(PlaybackItem(index, cached))
                            continue
                        }

                        // Progressive first item: whole-sentence pieces (Rust splitter), same index.
                        val pieces = if (isProgressiveLang(sentenceLang) &&
                            (producedCount == 0 || wouldRunDry(normalizedText.length, rate))
                        ) {
                            SupertonicTTS.chunkTextMax(normalizedText, sentenceLang, PROGRESSIVE_MAX_LEN)
                        } else {
                            listOf(normalizedText)
                        }

                        if (pieces.size <= 1) {
                            val synthStart = android.os.SystemClock.elapsedRealtime()
                            val audioData = SupertonicTTS.generateAudio(
                                normalizedText, sentenceLang, stylePath, 1.0f, bufferedSeconds(rate), steps, VOLUME_BOOST_FACTOR, null, sibilanceMode
                            )
                            perfLogItem(index, 0, synthStart, audioData, steps, normalizedText.length)

                            if (audioData != null && audioData.isNotEmpty()) {
                                com.brahmadeo.supertonic.tts.utils.PcmCache.put(cacheKey, audioData)
                                holdForNextItem(index, audioData)
                                emit(PlaybackItem(index, audioData))
                            }
                        } else {
                            val whole = ByteArrayOutputStream()
                            var complete = true
                            for ((pieceIndex, piece) in pieces.withIndex()) {
                                while (!isPlaying && isSynthesizing && isActive) {
                                    delay(100.milliseconds)
                                }
                                if (SupertonicTTS.isCancelled() || !isActive || !isSynthesizing) { complete = false; break }
                                val pieceKey = com.brahmadeo.supertonic.tts.utils.PcmCache.key(
                                    SupertonicTTS.currentModelKey(), piece, sentenceLang, stylePath,
                                    steps, sibilanceMode, VOLUME_BOOST_FACTOR
                                )
                                val prefetched = com.brahmadeo.supertonic.tts.utils.PcmCache.get(pieceKey)
                                val pieceData = if (prefetched != null) {
                                    Log.i(SupertonicTTS.PERF_TAG, "item idx=$index piece=${pieceIndex + 1} cache_hit (prefetched)")
                                    perfProducedFrames.addAndGet((prefetched.size / 2).toLong())
                                    prefetched
                                } else {
                                    val synthStart = android.os.SystemClock.elapsedRealtime()
                                    val d = SupertonicTTS.generateAudio(
                                        piece, sentenceLang, stylePath, 1.0f, bufferedSeconds(rate), steps, VOLUME_BOOST_FACTOR, null, sibilanceMode
                                    )
                                    perfLogItem(index, pieceIndex + 1, synthStart, d, steps, piece.length)
                                    d
                                }
                                if (pieceData == null || pieceData.isEmpty()) { complete = false; continue }
                                if (producedCount == 0 && pieceIndex + 1 < pieces.size) {
                                    // Also for a prefetched piece; a cached next piece ends the hold at once.
                                    startHoldMs = startHoldFor(
                                        pieces[pieceIndex + 1].length,
                                        (pieceData.size / 2) * 1000L / rate.coerceAtLeast(1)
                                    )
                                }
                                val out = if (whole.size() > 0) {
                                    perfProducedFrames.addAndGet((pieceSilence.size / 2).toLong())
                                    pieceSilence + pieceData
                                } else pieceData
                                whole.write(out)
                                emit(PlaybackItem(index, out))
                            }
                            if (complete && whole.size() > 0) {
                                com.brahmadeo.supertonic.tts.utils.PcmCache.put(cacheKey, whole.toByteArray())
                            }
                        }
                    }
                    
                    // If we finish generating before reaching the target, complete anyway
                    if (!preBufferComplete.isCompleted) {
                        preBufferComplete.complete(Unit)
                    }
                    channel.close()

                    if (!SupertonicTTS.isCancelled() && isActive && isSynthesizing) {
                        try {
                            prefetchNextQueueItem(stylePath, lang)
                        } catch (e: Exception) {
                            Log.w(TAG, "Queue prefetch failed", e)
                        }
                    }
                }

                // Wait until the first piece is ready
                preBufferComplete.await()
                
                withContext(Dispatchers.Main) {
                    // A pause may have arrived while buffering: report the real state.
                    updatePlaybackState(if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED)
                    notifyListenerState(isPlaying)
                    // Swap the "Synthesizing / Cancel" notification for Pause/Play controls.
                    updateNotification(getString(if (isPlaying) R.string.notif_playing else R.string.notif_paused))
                }

                // Consumer
                for (item in channel) {
                    if (SupertonicTTS.isCancelled() || !isActive || !isSynthesizing) break
                    
                withContext(Dispatchers.Main) {
                    currentSentenceIndex = item.index
                    notifyListenerProgress(item.index, totalSentences)
                }
                    
                    playAudioDataBlocking(item.data)
                }

                if (!SupertonicTTS.isCancelled() && isSynthesizing) {
                    // Let a running queue prefetch finish here, off the main thread: it holds the engine lock.
                    producer.join()
                    awaitTailPlayed()
                    SupertonicTTS.reset() // Explicit JNI Handshake before the next item
                }

                withContext(Dispatchers.Main) {
                    if (isSynthesizing && isActive) {
                        val wasCancelled = SupertonicTTS.isCancelled()
                        isSynthesizing = false
                        
                        if (!wasCancelled) {
                            notifyListenerProgress(totalSentences, totalSentences)
                        }
                        
                        notifyListenerState(true)

                        if (!wasCancelled) {
                            // Check queue for next item
                            val nextItem = QueueManager.next()
                            if (nextItem != null) {
                                synthesizeAndPlay(nextItem.text, nextItem.lang, nextItem.stylePath, nextItem.speed, nextItem.steps, nextItem.startIndex)
                            } else {
                                checkAutoPlayNextOrStop()
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Waits until the last item was really heard. playAudioDataBlocking() returns early so the next
     * item can follow without a gap; at the end of a text that would cut off the last word, or
     * finish the text although the user paused it.
     */
    private suspend fun awaitTailPlayed() {
        var lastHead = -1L
        var stalledPolls = 0
        var maxStalledPolls = 100 // ~2 s for a slow output (Bluetooth) to start or resume
        while (currentCoroutineContext().isActive && isSynthesizing) {
            if (!isPlaying) {
                lastHead = -1L
                stalledPolls = 0
                maxStalledPolls = 100
                delay(100.milliseconds)
                continue
            }
            val head = try { audioTrack?.playbackHeadPosition?.toLong() } catch (_: Exception) { null } ?: return
            if (head >= perfProducedFrames.get()) return
            if (head == lastHead) {
                if (++stalledPolls >= maxStalledPolls) return // nothing left to hear
            } else {
                if (lastHead >= 0) maxStalledPolls = 25 // it is moving: ~0.5 s without progress is the end
                stalledPolls = 0
                lastHead = head
            }
            delay(20.milliseconds)
        }
    }

    private suspend fun playAudioDataBlocking(data: ByteArray) {
        if (!currentCoroutineContext().isActive) return
        val rate = SupertonicTTS.getAudioSampleRate()
        
        // Reuse or create AudioTrack
        var track: AudioTrack? = null
        synchronized(this) {
            track = audioTrack
            try {
                if (track == null || lastTrackRate != rate || track.state == AudioTrack.STATE_UNINITIALIZED) {
                    try { track?.release() } catch (_: Exception) {}
                    
                    val minBufferSize = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT) * 4
                    val builder = AudioTrack.Builder()
                        .setAudioAttributes(AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                        .setAudioFormat(AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                        .setBufferSizeInBytes(minBufferSize)
                        .setTransferMode(AudioTrack.MODE_STREAM)

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        builder.setContext(attributionContext)
                    }

                    track = builder.build()
                    try {
                        val params = PlaybackParams().apply { speed = playbackSpeed }
                        track.playbackParams = params
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to set initial playbackParams on AudioTrack", e)
                    }
                    
                    audioTrack = track
                    lastTrackRate = rate
                } else {
                    try {
                        val params = track.playbackParams
                        if (params.speed != playbackSpeed) {
                            params.speed = playbackSpeed
                            track.playbackParams = params
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to update playbackParams on reused AudioTrack", e)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create AudioTrack", e)
                return
            }
        }
        
        val safeTrack = track ?: return
        if (safeTrack.state != AudioTrack.STATE_INITIALIZED) return

        withContext(Dispatchers.Main) {
            if (isPlaying && safeTrack.state == AudioTrack.STATE_INITIALIZED && safeTrack.playState != AudioTrack.PLAYSTATE_PLAYING) {
                try {
                    safeTrack.play()
                } catch (e: IllegalStateException) {
                    Log.e(TAG, "Failed to start AudioTrack", e)
                }
                notifyListenerState(true)
                updatePlaybackState(PlaybackStateCompat.STATE_PLAYING)
            }
        }
        
        // Use a small wait logic to keep progress UI somewhat in sync
        // but start writing the next chunk before this one is fully finished.
        val startHead = try { safeTrack.playbackHeadPosition } catch (_: Exception) { 0 }
        
        // Write data in loop to handle pause/resume gracefully
        var offset = 0
        while (offset < data.size && currentCoroutineContext().isActive && isSynthesizing) {
            if (!isPlaying) {
                if (safeTrack.state == AudioTrack.STATE_INITIALIZED && safeTrack.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    try { safeTrack.pause() } catch (_: Exception) {}
                }
                delay(100.milliseconds)
                continue
            } else {
                if (safeTrack.state == AudioTrack.STATE_INITIALIZED && safeTrack.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    try {
                        safeTrack.play()
                    } catch (e: IllegalStateException) {
                        Log.e(TAG, "Failed to start AudioTrack in loop", e)
                        break
                    }
                }
            }
            
            val toWrite = (data.size - offset).coerceAtMost(AUDIO_WRITE_CHUNK_SIZE)
            val written = try {
                safeTrack.write(data, offset, toWrite, AudioTrack.WRITE_BLOCKING)
            } catch (e: Exception) {
                Log.e(TAG, "AudioTrack write exception", e)
                -1
            }
            
            if (written > 0) {
                offset += written
            } else {
                if (written == 0 && !isPlaying) {
                    // pause() interrupts a blocking write: keep the rest of the item for the resume.
                    delay(20.milliseconds)
                    continue
                }
                if (written < 0) {
                    Log.e(TAG, "AudioTrack write error: $written")
                } else {
                    Log.w(TAG, "AudioTrack write returned 0, stopping chunk playback")
                }
                break
            }
        }

        // To keep the progress indicator moving roughly with the audio, 
        // we wait until the head has moved significantly.
        // We leave about 100ms of "overlap" to ensure zero gap.
        // Hand over to the next item before this one runs dry. The margin is in source frames, so
        // scale it with the playback speed (at 2.5x, 100 ms of source is only 40 ms real time and
        // the 50 ms poll overshot it, causing underruns between items/pieces).
        val marginFrames = maxOf(rate / 10, (rate * 0.3f * playbackSpeed).toInt())
        val samplesToWait = offset / 2 - marginFrames // only what was really written
        // The head does not move while paused, so a pause here waits for resume or stop.
        while (currentCoroutineContext().isActive && isSynthesizing) {
            val currentHead = try { safeTrack.playbackHeadPosition } catch (_: Exception) { startHead + samplesToWait }
            val headMove = currentHead - startHead
            if (headMove >= samplesToWait) break
            delay(20.milliseconds)
        }
    }

    override fun onProgress(sessionId: Long, current: Int, total: Int) {}
    override fun onAudioChunk(sessionId: Long, data: ByteArray) {}

    fun play() {
        resumeOnFocusGain = false
        if (!isPlaying && !isSynthesizing && audioTrack == null) {
            // Nothing to resume (session finished or stopped), e.g. a headset Play after the end.
            notifyListenerState(false)
            return
        }
        if (!isPlaying) {
            if (requestAudioFocus()) {
                pauseTimeoutJob?.cancel() // only once focus is granted, so a refused resume still times out
                perfMarkStart("resume")
                if (isSynthesizing) wakeLock?.acquire(10 * 60 * 1000L)
                isPlaying = true
                try {
                    if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                        audioTrack?.play()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error playing audio track", e)
                }
                notifyListenerState(true)
                updatePlaybackState(PlaybackStateCompat.STATE_PLAYING)
                startForegroundService(getString(R.string.notif_playing), true)
            }
        } else {
            notifyListenerState(true)
        }
    }

    fun pause() {
        resumeOnFocusGain = false
        if (isPlaying) {
            isPlaying = false
            try {
                if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                    audioTrack?.pause()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error pausing audio track", e)
            }
            notifyListenerState(false)
            updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
            updateNotification(getString(R.string.notif_paused))
            if (wakeLock?.isHeld == true) wakeLock?.release()
            pauseTimeoutJob?.cancel()
            pauseTimeoutJob = serviceScope.launch {
                delay(MAX_PAUSE_MS)
                if (!isPlaying) {
                    Log.i(TAG, "Paused for too long, stopping playback")
                    stopServicePlayback()
                }
            }
        } else {
            notifyListenerState(false)
        }
    }

    fun stopPlayback(removeNotification: Boolean = true) {
        pauseTimeoutJob?.cancel()
        synchronized(this) {
            isPlaying = false
            try {
                if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                    audioTrack?.stop()
                }
                audioTrack?.release()
            } catch (_: Exception) { }
            audioTrack = null
        }
        resumeOnFocusGain = false
        notifyListenerState(false)
        abandonAudioFocus()
        
        if (isTransitioningChapter) {
            isTransitioningChapter = false
            notifyListenerTransitioning(false)
        }
        loadChapterJob?.cancel()

        if (removeNotification) {
            currentSentenceIndex = -1
            if (wakeLock?.isHeld == true) wakeLock?.release()
            setSleepTimer(0)
            getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit {
                putBoolean("is_playing", false)
            }
                
            notifyListenerPlaybackStopped()
            updatePlaybackState(PlaybackStateCompat.STATE_STOPPED)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    fun stopServicePlayback() {
        isPlaying = false
        try {
            if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                audioTrack?.pause()
            }
        } catch (_: Exception) {}

        serviceScope.launch {
            SupertonicTTS.setCancelled(true)
            isSynthesizing = false
            synthesisJob?.cancelAndJoin()
            stopPlayback()
        }
    }

    private fun notifyListenerState(playing: Boolean) {
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try {
                listeners.getBroadcastItem(i).onStateChanged(playing, audioTrack != null || isSynthesizing, isSynthesizing)
            } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    private fun notifyListenerProgress(current: Int, total: Int) {
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try {
                listeners.getBroadcastItem(i).onProgress(current, total)
            } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    private fun notifyListenerChapterChanged(newText: String, chapterHref: String?, pageIndex: Int) {
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try {
                listeners.getBroadcastItem(i).onChapterChanged(newText, chapterHref, pageIndex)
            } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    private fun notifyListenerTransitioning(isTransitioning: Boolean) {
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try {
                listeners.getBroadcastItem(i).onTransitioningChanged(isTransitioning)
            } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    private fun notifyListenerPlaybackStopped() {
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try {
                listeners.getBroadcastItem(i).onPlaybackStopped()
            } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    private fun notifyListenerExportComplete(success: Boolean, path: String) {
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try {
                listeners.getBroadcastItem(i).onExportComplete(success, path)
            } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    private fun requestAudioFocus(): Boolean {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(this)
                .build()
            return audioManager.requestAudioFocus(focusRequest!!) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            return audioManager.requestAudioFocus(this, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }
    
    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(this)
        }
    }

    override fun onAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> stopServicePlayback()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (isPlaying) {
                    resumeOnFocusGain = true
                    isPlaying = false
                    try {
                        if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                            audioTrack?.pause()
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error pausing on focus loss", e)
                    }
                    notifyListenerState(false)
                    updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                try {
                    audioTrack?.setVolume(0.2f)
                } catch (_: Exception) {}
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                try {
                    audioTrack?.setVolume(1.0f)
                } catch (_: Exception) {}
                if (resumeOnFocusGain) play()
            }
        }
    }

    fun exportAudio(text: String, lang: String, stylePath: String, speed: Float, steps: Int, outputFile: File) {
        serviceScope.launch {
            if (synthesisJob?.isActive == true) {
                SupertonicTTS.setCancelled(true)
                synthesisJob?.cancelAndJoin()
            }
            
            stopPlayback(removeNotification = false)
            SupertonicTTS.setCancelled(false)
            isSynthesizing = true
            notifyListenerState(false)
            startForegroundService(getString(R.string.notif_exporting), false)
            
            synthesisJob = launch(Dispatchers.IO) {
                var exportSuccess = false
                try {
                    val modelVersion = when {
                        stylePath.contains("/v3/") || stylePath.contains("${File.separator}v3${File.separator}") -> "v3"
                        stylePath.contains("/v2/") || stylePath.contains("${File.separator}v2${File.separator}") -> "v2"
                        stylePath.contains("/v1/") || stylePath.contains("${File.separator}v1${File.separator}") -> "v1"
                        else -> {
                            val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
                            val preferredEngine = prefs.getString("preferred_model_engine", "default") ?: "default"
                            com.brahmadeo.supertonic.tts.utils.AssetManager.resolveModelVersion(preferredEngine, lang)
                        }
                    }
                    val modelPath = File(filesDir, "$modelVersion/onnx").absolutePath
                    val libPath = applicationInfo.nativeLibraryDir + "/libonnxruntime.so"
                    if (!SupertonicTTS.isInitialized(modelPath)) {
                        Log.i(TAG, "Export: Reinitializing engine for $modelVersion at $modelPath")
                        SupertonicTTS.initialize(modelPath, libPath)
                    }

                    val sentences = textNormalizer.splitIntoSentences(text, lang)
                    if (sentences.isEmpty()) {
                        Log.w(TAG, "Export: No sentences found")
                        return@launch
                    }

                    val outputStream = ByteArrayOutputStream()
                    for ((index, sentence) in sentences.withIndex()) {
                        if (!isActive || SupertonicTTS.isCancelled()) break
                        
                        withContext(Dispatchers.Main) {
                            notifyListenerProgress(index + 1, sentences.size)
                        }

                        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
                        val isAdvancedEnabled = prefs.getBoolean("is_advanced_normalization", false)
                        val sibilanceMode = prefs.getInt("sibilance_reduction_mode", 1)
                        val normalizedText = textNormalizer.normalize(sentence, lang, isAdvancedEnabled)

                        val exportSpeed = speed.coerceIn(SupertonicTTS.MIN_SPEED, SupertonicTTS.MAX_NEURAL_SPEED)
                        val audioData = SupertonicTTS.generateAudio(normalizedText, lang, stylePath, exportSpeed, 0.0f, steps, VOLUME_BOOST_FACTOR, null, sibilanceMode)
                        if (audioData != null && audioData.isNotEmpty()) {
                            outputStream.write(audioData)
                        } else if (SupertonicTTS.isCancelled()) {
                            break
                        }
                    }
                    
                    if (isActive && !SupertonicTTS.isCancelled() && outputStream.size() > 0) {
                        WavUtils.saveWav(outputFile, outputStream.toByteArray(), SupertonicTTS.getAudioSampleRate())
                        exportSuccess = true
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Export failed", e)
                } finally {
                    withContext(Dispatchers.Main) {
                        isSynthesizing = false
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        notifyListenerExportComplete(exportSuccess, outputFile.absolutePath)
                        notifyListenerState(false)
                    }
                }
            }
        }
    }

    private fun updatePlaybackState(state: Int) {
        val playbackState = PlaybackStateCompat.Builder()
            .setActions(PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or PlaybackStateCompat.ACTION_STOP)
            .setState(state, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1.0f)
            .build()
        mediaSession.setPlaybackState(playbackState)
    }

    private fun startForegroundService(status: String, showControls: Boolean) {
        // Promote to a started service so it doesn't die when all activities unbind
        startService(Intent(this, PlaybackService::class.java))

        val notification = buildNotification(status, showControls)
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
    }

    private fun updateNotification(status: String) {
        val notificationManager = attributionContext.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, buildNotification(status, true))
    }

    /**
     * Notification buttons target this service directly. The previous MediaButtonReceiver
     * PendingIntents were null because no MEDIA_BUTTON receiver is declared, so the buttons did nothing.
     */
    private fun serviceActionIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, PlaybackService::class.java).setAction(action)
        return PendingIntent.getService(this, requestCode, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun buildNotification(status: String, showControls: Boolean): android.app.Notification {
        val activityIntent = Intent(this, com.brahmadeo.supertonic.tts.PlaybackActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("is_resume", true)
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, activityIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(status)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setStyle(androidx.media.app.NotificationCompat.MediaStyle().setMediaSession(mediaSession.sessionToken).setShowActionsInCompactView(0))

        val coverIcon = getBookCoverIcon()
        if (coverIcon != null) {
            builder.setLargeIcon(coverIcon)
        }

        if (showControls) {
            if (isPlaying) {
                builder.addAction(android.R.drawable.ic_media_pause, getString(R.string.notif_paused),
                    serviceActionIntent(ACTION_NOTIF_PAUSE, 1))
            } else {
                builder.addAction(android.R.drawable.ic_media_play, getString(R.string.yes), // No play string in resources, reusing yes for now or just generic
                    serviceActionIntent(ACTION_NOTIF_PLAY, 2))
            }
        } else {
             builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.cancel),
                serviceActionIntent(ACTION_NOTIF_STOP, 3))
        }
        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Playback", NotificationManager.IMPORTANCE_LOW)
            val manager = attributionContext.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private var sleepTimerJob: Job? = null

    fun setSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        if (minutes == 0) {
            sleepTimerSecondsRemaining = 0
            notifyListenerSleepTimer(0)
        } else {
            sleepTimerSecondsRemaining = minutes * 60
            notifyListenerSleepTimer(sleepTimerSecondsRemaining)
            startSleepTimerCountdown()
        }
    }

    private fun startSleepTimerCountdown() {
        sleepTimerJob = serviceScope.launch {
            while (sleepTimerSecondsRemaining > 0) {
                delay(1000L.milliseconds)
                if (isPlaying) {
                    sleepTimerSecondsRemaining -= 1
                    notifyListenerSleepTimer(sleepTimerSecondsRemaining)
                }
            }
            
            val intent = Intent("com.brahmadeo.supertonic.tts.SLEEP_TIMER_EXPIRED").apply {
                setPackage(packageName)
            }
            sendBroadcast(intent)
            stopServicePlayback()
        }
    }

    private fun checkAutoPlayNextOrStop() {
        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        val autoPlayNext = prefs.getBoolean("pref_auto_play_next", false)
        val bookPath = prefs.getString("last_book_path", null)

        if (autoPlayNext && !bookPath.isNullOrEmpty()) {
            loadAndPlayNextChapterOrPage(bookPath)
        } else {
            stopPlayback()
        }
    }

    private fun loadAndPlayNextChapterOrPage(bookPath: String) {
        val ebookFile = File(bookPath)
        if (!ebookFile.exists()) {
            stopPlayback()
            return
        }

        isTransitioningChapter = true
        notifyListenerTransitioning(true)
        wakeLock?.acquire(5 * 60 * 1000L)

        loadChapterJob?.cancel()
        loadChapterJob = serviceScope.launch {
            val pubResult = ebookParser.openPublication(ebookFile)
            val publication = pubResult.getOrNull()
            if (publication == null) {
                isTransitioningChapter = false
                notifyListenerTransitioning(false)
                stopPlayback()
                return@launch
            }

            val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
            val currentLang = prefs.getString("last_lang", "en") ?: "en"
            val currentVoicePath = prefs.getString("last_voice_path", "") ?: ""
            val currentSpeed = prefs.getFloat("last_speed", 1.1f)
            val currentSteps = prefs.getInt("last_steps", 5)
            val currentChapterHref = prefs.getString("last_chapter_href", null)
            val currentPageIndex = prefs.getInt("last_page_index", -1)

            val conformsToPdf = publication.metadata.conformsTo.contains(org.readium.r2.shared.publication.Publication.Profile.PDF)
            val isPdfMediaType = publication.readingOrder.firstOrNull()?.mediaType?.matches(org.readium.r2.shared.util.mediatype.MediaType.PDF) == true
            val isPdf = conformsToPdf || isPdfMediaType

            if (isPdf) {
                val nextPageIndex = currentPageIndex + 1
                val totalPages = publication.positions().size
                if (nextPageIndex in 0 until totalPages) {
                    val extractResult = ebookParser.extractPages(ebookFile, publication, listOf(nextPageIndex))
                    extractResult.onSuccess { nextText ->
                        val preparedText = prepareTextForTts(nextText, currentLang)
                        
                        prefs.edit {
                            putString("last_text", preparedText)
                                .putInt("last_page_index", nextPageIndex)
                                .remove("last_chapter_href")
                                .putInt("last_index", 0)
                        }
                        
                        com.brahmadeo.supertonic.tts.utils.EbookManager.setLastReadChapter(this@PlaybackService, bookPath, "page_$nextPageIndex")
                        

                        notifyListenerChapterChanged(preparedText, null, nextPageIndex)

                        SupertonicTTS.reset()
                        synthesizeAndPlay(preparedText, currentLang, currentVoicePath, currentSpeed, currentSteps, 0)

                        isTransitioningChapter = false
                        notifyListenerTransitioning(false)
                    }.onFailure {
                        isTransitioningChapter = false
                        notifyListenerTransitioning(false)
                        stopPlayback()
                    }
                } else {
                    isTransitioningChapter = false
                    notifyListenerTransitioning(false)
                    stopPlayback()
                }
            } else {
                val toc = publication.tableOfContents
                val links = toc.ifEmpty { publication.readingOrder }
                
                fun List<org.readium.r2.shared.publication.Link>.flatten(): List<org.readium.r2.shared.publication.Link> {
                    val result = mutableListOf<org.readium.r2.shared.publication.Link>()
                    fun traverse(links: List<org.readium.r2.shared.publication.Link>) {
                        for (link in links) {
                            result.add(link)
                            traverse(link.children)
                        }
                    }
                    traverse(this)
                    return result
                }
                
                val flatLinks = links.flatten()
                val currentIndex = flatLinks.indexOfFirst { it.href.toString() == currentChapterHref }

                var nextIndex = if (currentIndex != -1) currentIndex + 1 else -1
                while (nextIndex != -1 && nextIndex < flatLinks.size) {
                    val candidate = flatLinks[nextIndex]
                    if (ebookParser.shouldSkipNotesChapter(publication, candidate)) {
                        Log.i(TAG, "Auto-play: skipping consumed notes chapter ${candidate.href}")
                        nextIndex++
                    } else {
                        break
                    }
                }

                if (nextIndex != -1 && nextIndex < flatLinks.size) {
                    val nextLink = flatLinks[nextIndex]
                    val nextHref = nextLink.href.toString()
                    
                    val extractResult = ebookParser.extractText(publication, nextLink)
                    extractResult.onSuccess { nextText ->
                        val preparedText = prepareTextForTts(nextText, currentLang)
                        
                        prefs.edit {
                            putString("last_text", preparedText)
                                .putString("last_chapter_href", nextHref)
                                .remove("last_page_index")
                                .putInt("last_index", 0)
                        }
                        
                        com.brahmadeo.supertonic.tts.utils.EbookManager.setLastReadChapter(this@PlaybackService, bookPath, nextHref)
                        

                        notifyListenerChapterChanged(preparedText, nextHref, -1)

                        SupertonicTTS.reset()
                        synthesizeAndPlay(preparedText, currentLang, currentVoicePath, currentSpeed, currentSteps, 0)
                        
                        isTransitioningChapter = false
                        notifyListenerTransitioning(false)
                    }.onFailure {
                        isTransitioningChapter = false
                        notifyListenerTransitioning(false)
                        stopPlayback()
                    }
                } else {
                    isTransitioningChapter = false
                    notifyListenerTransitioning(false)
                    stopPlayback()
                }
            }
        }
    }

    private fun prepareTextForTts(text: String?, lang: String): String {
        if (text.isNullOrEmpty()) return ""
        val trimmed = text.trim()
        if (lang.lowercase().startsWith("ko")) {
            return trimmed
        }
        return if (trimmed.endsWith(" .")) trimmed else "$trimmed ."
    }

    private fun getBookCoverIcon(): android.graphics.drawable.Icon? {
        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        val bookPath = prefs.getString("last_book_path", null) ?: return null
        val lowerPath = bookPath.lowercase(java.util.Locale.US)
        
        val dir = File(cacheDir, "tts_output")
        if (!dir.exists()) dir.mkdirs()
        
        val uiMode = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        val isNightMode = uiMode == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val suffix = if (isNightMode) "dark" else "light"
        
        val epubFallbackFile = File(dir, "epub_fallback_$suffix.png")
        val pdfFallbackFile = File(dir, "pdf_fallback_$suffix.png")
        val bookCoverFile = File(dir, "current_book_cover.png")
        
        val targetFile: File
        
        if (lowerPath.endsWith(".epub")) {
            if (bookPath == cachedBookPath && bookCoverFile.exists()) {
                val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", bookCoverFile)
                return android.graphics.drawable.Icon.createWithContentUri(uri)
            }
            
            val rawCover = extractEpubCover(bookPath)
            if (rawCover != null) {
                val bitmap = scaleAndPadToSquare(rawCover)
                if (bitmap != rawCover) {
                    rawCover.recycle()
                }
                
                try {
                    java.io.FileOutputStream(bookCoverFile).use { out ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    bitmap.recycle()
                    cachedBookPath = bookPath
                    targetFile = bookCoverFile
                } catch (e: Exception) {
                    Log.e("PlaybackService", "Error saving cover bitmap to file", e)
                    bitmap.recycle()
                    return null
                }
            } else {
                if (epubFallbackFile.exists()) {
                    targetFile = epubFallbackFile
                } else {
                    val bitmap = createFallbackCover(isPdf = false)
                    try {
                        java.io.FileOutputStream(epubFallbackFile).use { out ->
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                        }
                        bitmap.recycle()
                        targetFile = epubFallbackFile
                    } catch (e: Exception) {
                        Log.e("PlaybackService", "Error saving epub fallback to file", e)
                        bitmap.recycle()
                        return null
                    }
                }
            }
        } else if (lowerPath.endsWith(".pdf")) {
            if (pdfFallbackFile.exists()) {
                targetFile = pdfFallbackFile
            } else {
                val bitmap = createFallbackCover(isPdf = true)
                try {
                    java.io.FileOutputStream(pdfFallbackFile).use { out ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    bitmap.recycle()
                    targetFile = pdfFallbackFile
                } catch (e: Exception) {
                    Log.e("PlaybackService", "Error saving pdf fallback to file", e)
                    bitmap.recycle()
                    return null
                }
            }
        } else {
            return null
        }
        
        val uri = androidx.core.content.FileProvider.getUriForFile(
            this,
            "$packageName.fileprovider",
            targetFile
        )
        return android.graphics.drawable.Icon.createWithContentUri(uri)
    }

    private fun extractEpubCover(filePath: String): Bitmap? {
        val file = File(filePath)
        if (!file.exists()) return null
        
        try {
            java.util.zip.ZipFile(file).use { zip ->
                // 1. Read META-INF/container.xml to find the OPF path
                val containerEntry = zip.getEntry("META-INF/container.xml") ?: return null
                val containerXml = zip.getInputStream(containerEntry).bufferedReader().use { it.readText() }
                
                val opfRegex = Regex("""<rootfile[^>]+full-path=["']([^"']+)["']""")
                val matchResult = opfRegex.find(containerXml) ?: return null
                val opfPath = matchResult.groupValues[1]
                
                val opfEntry = zip.getEntry(opfPath) ?: return null
                val opfXml = zip.getInputStream(opfEntry).bufferedReader().use { it.readText() }
                
                // 2. Locate the cover image href from the OPF file
                var coverHref: String? = null
                
                // Method A: Check manifest item with properties="cover-image" (EPUB 3)
                val propertiesRegex = Regex("""<item[^>]+href=["']([^"']+)["'][^>]+properties=["']cover-image["']""")
                val matchProp = propertiesRegex.find(opfXml)
                if (matchProp != null) {
                    coverHref = matchProp.groupValues[1]
                }
                
                // Method B: Check metadata tag name="cover" content="id"
                if (coverHref == null) {
                    val coverMetaRegex = Regex("""<meta[^>]+name=["']cover["'][^>]+content=["']([^"']+)["']""")
                    val matchMeta = coverMetaRegex.find(opfXml)
                    if (matchMeta != null) {
                        val coverId = matchMeta.groupValues[1]
                        val itemRegex = Regex("""<item[^>]+id=["']${Regex.escape(coverId)}["'][^>]+href=["']([^"']+)["']""")
                        val matchItem = itemRegex.find(opfXml)
                        if (matchItem != null) {
                            coverHref = matchItem.groupValues[1]
                        }
                    }
                }
                
                val coverZipPath = if (coverHref != null) {
                    val opfDir = File(opfPath).parent?.replace("\\", "/")
                    val hrefResolved = coverHref.replace("\\", "/")
                    if (!opfDir.isNullOrEmpty()) {
                        normalizePath("$opfDir/$hrefResolved")
                    } else {
                        hrefResolved
                    }
                } else null
                
                if (coverZipPath != null) {
                    val coverEntry = zip.getEntry(coverZipPath) ?: zip.getEntry(coverHref ?: "")
                    if (coverEntry != null) {
                        zip.getInputStream(coverEntry).use { input ->
                            return BitmapFactory.decodeStream(input)
                        }
                    }
                }
                
                // Method C: Fallback to scanning ZIP files for anything with "cover" and an image extension
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val name = entry.name.lowercase()
                    if (name.contains("cover") && (name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png") || name.endsWith(".webp"))) {
                        zip.getInputStream(entry).use { input ->
                            return BitmapFactory.decodeStream(input)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("PlaybackService", "Error extracting EPUB cover", e)
        }
        return null
    }

    private fun normalizePath(path: String): String {
        val parts = path.split("/")
        val result = mutableListOf<String>()
        for (part in parts) {
            if (part == "..") {
                if (result.isNotEmpty()) result.removeAt(result.size - 1)
            } else if (part != "." && part.isNotEmpty()) {
                result.add(part)
            }
        }
        return result.joinToString("/")
    }

    private fun scaleAndPadToSquare(bitmap: Bitmap): Bitmap {
        val targetSize = 1024
        val width = bitmap.width
        val height = bitmap.height
        
        val maxDim = maxOf(width, height)
        val scale = targetSize.toFloat() / maxDim
        val newWidth = (width * scale).toInt()
        val newHeight = (height * scale).toInt()
        
        val scaledBitmap = bitmap.scale(newWidth, newHeight)
        val outputBitmap = createBitmap(targetSize, targetSize)
        val canvas = android.graphics.Canvas(outputBitmap)
        
        val left = (targetSize - newWidth) / 2f
        val top = (targetSize - newHeight) / 2f
        
        canvas.drawBitmap(scaledBitmap, left, top, null)
        
        if (scaledBitmap != bitmap) {
            scaledBitmap.recycle()
        }
        
        return outputBitmap
    }

    private fun createFallbackCover(isPdf: Boolean): Bitmap {
        val size = 768
        val bitmap = createBitmap(size, size)
        val canvas = android.graphics.Canvas(bitmap)
        
        // Detect Day/Night mode
        val uiMode = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        val isNightMode = uiMode == android.content.res.Configuration.UI_MODE_NIGHT_YES
        
        // Day/Night aware colors (vibrant for light mode, deep/muted for dark mode)
        val startColor = if (isPdf) {
            if (isNightMode) 0xFF880E4F.toInt() else 0xFFE57373.toInt()
        } else {
            if (isNightMode) 0xFF1A237E.toInt() else 0xFF7986CB.toInt()
        }
        
        val endColor = if (isPdf) {
            if (isNightMode) 0xFF2D0010.toInt() else 0xFFC62828.toInt()
        } else {
            if (isNightMode) 0xFF0A0E29.toInt() else 0xFF3F51B5.toInt()
        }
        
        val shader = android.graphics.LinearGradient(
            0f, 0f, size.toFloat(), size.toFloat(),
            startColor, endColor,
            android.graphics.Shader.TileMode.CLAMP
        )
        
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        paint.shader = shader
        
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
        
        paint.shader = null
        paint.color = 0x33FFFFFF
        
        val bookWidth = size * 0.4f
        val bookHeight = size * 0.55f
        val left = (size - bookWidth) / 2f
        val top = (size - bookHeight) / 2f
        val right = left + bookWidth
        val bottom = top + bookHeight
        
        canvas.drawRoundRect(left, top, right, bottom, 24f, 24f, paint)
        
        paint.color = 0x22000000
        canvas.drawRect(left, top, left + (bookWidth * 0.15f), bottom, paint)
        
        paint.color = 0xFFFFFFFF.toInt()
        paint.textSize = 64f
        paint.textAlign = android.graphics.Paint.Align.CENTER
        paint.typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
        
        val formatText = if (isPdf) "PDF" else "EPUB"
        val fontMetrics = paint.fontMetrics
        val textY = (size / 2f) - (fontMetrics.descent + fontMetrics.ascent) / 2f
        
        canvas.drawText(formatText, size / 2f, textY, paint)
        
        return bitmap
    }

    override fun onDestroy() {
        super.onDestroy()
        SupertonicTTS.setCancelled(true)
        sleepTimerJob?.cancel()
        loadChapterJob?.cancel()
        if (wakeLock?.isHeld == true) {
            try { wakeLock?.release() } catch (_: Exception) {}
        }
        mediaSession.release()
        try {
            audioTrack?.release()
        } catch (_: Exception) {}
        serviceScope.cancel()
        abandonAudioFocus()
    }
}
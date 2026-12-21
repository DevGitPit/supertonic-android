package com.brahmadeo.supertonic.tts.service

import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import android.util.Log
import android.content.Context
import android.os.Build
import com.brahmadeo.supertonic.tts.SupertonicTTS
import com.brahmadeo.supertonic.tts.utils.AssetManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

class SupertonicTextToSpeechService : TextToSpeechService() {

    private val serviceScope = CoroutineScope(Dispatchers.Main + Job())
    private var initJob: Job? = null

    private val attributionContext: Context by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            createAttributionContext("supertonic_playback")
        } else {
            this
        }
    }

    companion object {
        const val VOLUME_BOOST_FACTOR = 2.5f

        private val LANGUAGE_CODE_MAP = mapOf(
            "en" to "en", "eng" to "en",
            "ko" to "ko", "kor" to "ko",
            "es" to "es", "spa" to "es",
            "pt" to "pt", "por" to "pt",
            "fr" to "fr", "fra" to "fr", "fre" to "fr",
            "ja" to "ja", "jpn" to "ja",
            "ar" to "ar", "ara" to "ar",
            "bg" to "bg", "bul" to "bg",
            "cs" to "cs", "ces" to "cs", "cze" to "cs",
            "da" to "da", "dan" to "da",
            "de" to "de", "deu" to "de", "ger" to "de",
            "el" to "el", "ell" to "el", "gre" to "el",
            "et" to "et", "est" to "et",
            "fi" to "fi", "fin" to "fi",
            "hi" to "hi", "hin" to "hi",
            "hr" to "hr", "hrv" to "hr",
            "hu" to "hu", "hun" to "hu",
            "id" to "id", "ind" to "id",
            "it" to "it", "ita" to "it",
            "lt" to "lt", "lit" to "lt",
            "lv" to "lv", "lav" to "lv",
            "nl" to "nl", "nld" to "nl", "dut" to "nl",
            "pl" to "pl", "pol" to "pl",
            "ro" to "ro", "ron" to "ro", "rum" to "ro",
            "ru" to "ru", "rus" to "ru",
            "sk" to "sk", "slk" to "sk", "slo" to "sk",
            "sl" to "sl", "slv" to "sl",
            "sv" to "sv", "swe" to "sv",
            "tr" to "tr", "tur" to "tr",
            "uk" to "uk", "ukr" to "uk",
            "vi" to "vi", "vie" to "vi"
        )

        /** Normalizes an ISO 639-1/639-2 language code or locale tag to a supported 2-letter code. */
        internal fun normalizeLanguage(lang: String?): String {
            val primarySubtag = lang?.trim()?.lowercase(Locale.ROOT)
                ?.substringBefore('-')
                ?.substringBefore('_')
                ?: return "en"
            return LANGUAGE_CODE_MAP[primarySubtag] ?: "en"
        }

        /** Max piece length (bytes) for the progressive first chunk (whole sentences only). */
        const val PROGRESSIVE_MAX_LEN = 100
    }

    override fun onCreate() {
        super.onCreate()
        Log.i("SupertonicTTS", "Service created")
        com.brahmadeo.supertonic.tts.utils.LexiconManager.load(this)
        
        initJob = serviceScope.launch(Dispatchers.IO) {
            copyAssets()
            val prefs = attributionContext.getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
            val savedLang = prefs.getString("selected_lang", "en") ?: "en"
            val preferredEngine = prefs.getString("preferred_model_engine", "default") ?: "default"
            val modelVersion = AssetManager.resolveModelVersion(preferredEngine, savedLang)

            val modelPath = File(filesDir, "$modelVersion/onnx").absolutePath
            val libPath = applicationInfo.nativeLibraryDir + "/libonnxruntime.so"

            SupertonicTTS.initialize(modelPath, libPath)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }

    private fun getCurrentModelVersion(): String {
        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        val preferredEngine = prefs.getString("preferred_model_engine", "default") ?: "default"
        val savedLang = prefs.getString("selected_lang", "en") ?: "en"
        return AssetManager.resolveModelVersion(preferredEngine, savedLang)
    }

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int {
        val language = normalizeLanguage(lang)
        val prefs = attributionContext.getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        val preferredEngine = prefs.getString("preferred_model_engine", "default") ?: "default"
        val modelVersion = AssetManager.resolveModelVersion(preferredEngine, language)
        
        if (AssetManager.isLanguageSupported(modelVersion, language)) {
            val modelDir = File(filesDir, "$modelVersion/onnx")
            return if (modelDir.exists()) {
                if (!country.isNullOrEmpty()) TextToSpeech.LANG_COUNTRY_AVAILABLE else TextToSpeech.LANG_AVAILABLE
            } else {
                TextToSpeech.LANG_MISSING_DATA
            }
        }
        return TextToSpeech.LANG_NOT_SUPPORTED
    }

    override fun onGetLanguage(): Array<String> {
        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        val selectedLang = prefs.getString("selected_lang", "en") ?: "en"
        
        return when(selectedLang) {
            "ko" -> arrayOf("kor", "KOR", "")
            "es" -> arrayOf("spa", "ESP", "")
            "pt" -> arrayOf("por", "PRT", "")
            "fr" -> arrayOf("fra", "FRA", "")
            "ja" -> arrayOf("jpn", "JPN", "")
            "ar" -> arrayOf("ara", "ARA", "")
            "bg" -> arrayOf("bul", "BGR", "")
            "cs" -> arrayOf("ces", "CZE", "")
            "da" -> arrayOf("dan", "DNK", "")
            "de" -> arrayOf("deu", "DEU", "")
            "el" -> arrayOf("ell", "GRC", "")
            "et" -> arrayOf("est", "EST", "")
            "fi" -> arrayOf("fin", "FIN", "")
            "hi" -> arrayOf("hin", "IND", "")
            "hr" -> arrayOf("hrv", "HRV", "")
            "hu" -> arrayOf("hun", "HUN", "")
            "id" -> arrayOf("ind", "IDN", "")
            "it" -> arrayOf("ita", "ITA", "")
            "lt" -> arrayOf("lit", "LTU", "")
            "lv" -> arrayOf("lav", "LVA", "")
            "nl" -> arrayOf("nld", "NLD", "")
            "pl" -> arrayOf("pol", "POL", "")
            "ro" -> arrayOf("ron", "ROU", "")
            "ru" -> arrayOf("rus", "RUS", "")
            "sk" -> arrayOf("slk", "SVK", "")
            "sl" -> arrayOf("slv", "SVN", "")
            "sv" -> arrayOf("swe", "SWE", "")
            "tr" -> arrayOf("tur", "TUR", "")
            "uk" -> arrayOf("ukr", "UKR", "")
            "vi" -> arrayOf("vie", "VNM", "")
            else -> arrayOf("eng", "USA", "")
        }
    }

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int {
        return onIsLanguageAvailable(lang, country, variant)
    }

    override fun onLoadVoice(voiceName: String?): Int {
        if (voiceName == null) return TextToSpeech.ERROR
        if (voiceName.contains("-supertonic-")) {
            val langPrefix = voiceName.substringBefore("-supertonic-")
            val styleName = voiceName.substringAfter("-supertonic-")
            val prefs = attributionContext.getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
            val preferredEngine = prefs.getString("preferred_model_engine", "default") ?: "default"
            val modelVersion = AssetManager.resolveModelVersion(preferredEngine, langPrefix)
            if (AssetManager.isLanguageSupported(modelVersion, langPrefix)) {
                val sanitizedStyleName = File(styleName).name
                val file = File(filesDir, "$modelVersion/voice_styles/$sanitizedStyleName.json")
                if (file.exists()) return TextToSpeech.SUCCESS
            }
        }
        return TextToSpeech.ERROR
    }

    override fun onGetDefaultVoiceNameFor(lang: String?, country: String?, variant: String?): String {
        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        val selected = prefs.getString("selected_voice", "F3.json") ?: "F3.json"
        val voiceName = if (selected.endsWith(".json")) selected.substringBeforeLast(".") else selected
        
        val prefix = normalizeLanguage(lang)
        return "$prefix-supertonic-$voiceName"
    }

    override fun onGetVoices(): List<Voice> {
        val modelVersion = getCurrentModelVersion()
        val voicesList = mutableListOf<Voice>()
        val voiceNames = mutableListOf("M1", "M2", "M3", "M4", "M5", "F1", "F2", "F3", "F4", "F5")

        val voiceStyleDir = File(filesDir, "$modelVersion/voice_styles")
        if (voiceStyleDir.exists()) {
            val files = voiceStyleDir.listFiles { _, name -> name.endsWith(".json") }
            files?.forEach { file ->
                val nameWithoutExt = file.name.removeSuffix(".json")
                if (!voiceNames.contains(nameWithoutExt)) {
                    voiceNames.add(nameWithoutExt)
                }
            }
        }

        val supportedLangs = when (modelVersion) {
            "v1" -> listOf("en")
            "v2" -> listOf("en", "ko", "es", "pt", "fr")
            else -> listOf(
                "en", "ko", "ja", "ar", "bg", "cs", "da", "de", "el", "es", "et", "fi", "fr", "hi", "hr",
                "hu", "id", "it", "lt", "lv", "nl", "pl", "pt", "ro", "ru", "sk", "sl", "sv", "tr", "uk", "vi"
            )
        }

        val modelDir = File(filesDir, "$modelVersion/onnx")
        if (modelDir.exists()) {
            supportedLangs.forEach { langCode ->
                val locale = Locale.forLanguageTag(langCode)
                voiceNames.forEach { name ->
                    voicesList.add(Voice("$langCode-supertonic-$name", locale, Voice.QUALITY_VERY_HIGH, Voice.LATENCY_NORMAL, false, setOf()))
                }
            }
        }

        return voicesList
    }

    override fun onStop() {
        SupertonicTTS.setCancelled(true)
    }

    private val textNormalizer = com.brahmadeo.supertonic.tts.utils.TextNormalizer()

    private fun isProgressiveLang(lang: String): Boolean {
        val l = lang.lowercase()
        return !(l.startsWith("ko") || l.startsWith("ja") || l.startsWith("zh"))
    }

    override fun onSynthesizeText(request: SynthesisRequest?, callback: SynthesisCallback?) {
        if (request == null || callback == null) return
        SupertonicTTS.setCancelled(false)
        runBlocking {
            withTimeoutOrNull(5000.milliseconds) {
                initJob?.join()
            }
        }
        val rawText = request.charSequenceText?.toString() ?: return
        val effectiveSpeed = (request.speechRate / 100.0f).coerceIn(SupertonicTTS.MIN_SPEED, SupertonicTTS.MAX_NEURAL_SPEED)
        callback.start(SupertonicTTS.getAudioSampleRate(), android.media.AudioFormat.ENCODING_PCM_16BIT, 1)
        
        val requestedVoice = request.voiceName
        val requestedLang = normalizeLanguage(request.language)
        val prefs = attributionContext.getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        val preferredEngine = prefs.getString("preferred_model_engine", "default") ?: "default"

        val modelVersion = if (requestedVoice != null && requestedVoice.contains("-supertonic-")) {
             val langPrefix = requestedVoice.substringBefore("-supertonic-")
             AssetManager.resolveModelVersion(preferredEngine, langPrefix)
        } else {
             AssetManager.resolveModelVersion(preferredEngine, requestedLang)
        }
        
        val voiceFile = if (requestedVoice != null && requestedVoice.contains("-supertonic-")) {
            val fileName = requestedVoice.substringAfter("-supertonic-")
            // Sanitize fileName to prevent path traversal
            File(fileName).name + ".json"
        } else {
            prefs.getString("selected_voice", "F3.json") ?: "F3.json"
        }

        val voiceStyleDir = File(filesDir, "$modelVersion/voice_styles")
        var stylePath = File(voiceStyleDir, voiceFile).absolutePath
        
        // Ensure stylePath is within the intended directory
        if (!File(stylePath).canonicalPath.startsWith(voiceStyleDir.canonicalPath)) {
            stylePath = File(voiceStyleDir, "F3.json").absolutePath
        }
        
        // Handle Voice Mixing (Only if mixing is compatible with modelVersion)
        val isMixing = prefs.getBoolean("is_mixing_enabled", false)
        if (isMixing) {
            val voice2 = prefs.getString("selected_voice_2", "M2.json") ?: "M2.json"
            val stylePath2 = File(filesDir, "$modelVersion/voice_styles/$voice2").absolutePath
            val alpha = prefs.getFloat("mix_alpha", 0.5f)
            
            if (File(stylePath).exists() && File(stylePath2).exists()) {
                stylePath = "$stylePath;$stylePath2;$alpha"
            }
        }

        val steps = prefs.getInt("diffusion_steps", 5)

        // Ensure engine is initialized for the correct model
        val modelPath = File(filesDir, "$modelVersion/onnx").absolutePath
        val libPath = applicationInfo.nativeLibraryDir + "/libonnxruntime.so"
        if (!SupertonicTTS.isInitialized(modelPath)) {
            Log.i("SupertonicTTSService", "Reinitializing engine for $modelVersion at $modelPath")
            SupertonicTTS.initialize(modelPath, libPath)
        }
        
        try {
            val sentences = textNormalizer.splitIntoSentences(rawText, requestedLang)
            val requestStart = android.os.SystemClock.elapsedRealtime()
            var firstAudioLogged = false
            fun deliver(data: ByteArray) {
                if (!firstAudioLogged) {
                    // Logged before audioAvailable(), which blocks while earlier audio plays out.
                    firstAudioLogged = true
                    Log.i(SupertonicTTS.PERF_TAG, "tts_service first_ready_ms=${android.os.SystemClock.elapsedRealtime() - requestStart} chars=${rawText.length}")
                }
                var offset = 0
                while (offset < data.size) {
                    val length = 4096.coerceAtMost(data.size - offset)
                    callback.audioAvailable(data, offset, length)
                    offset += length
                }
            }
            var success = true
            for ((sentenceIndex, sentence) in sentences.withIndex()) {
                if (SupertonicTTS.isCancelled()) { success = false; break }

                val isAdvancedEnabled = prefs.getBoolean("is_advanced_normalization", false)
                val sibilanceMode = prefs.getInt("sibilance_reduction_mode", 1)
                val normalizedText = textNormalizer.normalize(sentence, requestedLang, isAdvancedEnabled)

                // Progressive first chunk: whole-sentence pieces (Rust splitter), each handed to
                // the framework as soon as it is ready, with the native 0.1 s gap in between.
                val pieces = if (sentenceIndex == 0 && isProgressiveLang(requestedLang)) {
                    SupertonicTTS.chunkTextMax(normalizedText, requestedLang, PROGRESSIVE_MAX_LEN)
                } else {
                    listOf(normalizedText)
                }
                for ((pieceIndex, piece) in pieces.withIndex()) {
                    if (SupertonicTTS.isCancelled()) { success = false; break }
                    val audioData = SupertonicTTS.generateAudio(piece, requestedLang, stylePath, effectiveSpeed, 0.0f, steps, VOLUME_BOOST_FACTOR, null, sibilanceMode)
                    if (audioData != null && audioData.isNotEmpty()) {
                        if (pieceIndex > 0) {
                            deliver(ByteArray(((SupertonicTTS.getAudioSampleRate() * 0.1f).toInt()) * 2))
                        }
                        deliver(audioData)
                    }
                }
                if (!success) break
            }
            // A stop during the last piece is not seen by the checks above.
            if (SupertonicTTS.isCancelled()) success = false
            if (success) callback.done() else callback.error()
        } finally {
            // Isolation handled in SupertonicTTS
        }
    }

    private fun copyAssets() {
        val filesDir = filesDir
        val assetManager = assets

        fun copyDir(assetPath: String, targetDir: File) {
            if (!targetDir.exists()) targetDir.mkdirs()
            val files = assetManager.list(assetPath) ?: return
            for (filename in files) {
                val fullAssetPath = "$assetPath/$filename"
                val subFiles = assetManager.list(fullAssetPath)
                if (!subFiles.isNullOrEmpty()) {
                    copyDir(fullAssetPath, File(targetDir, filename))
                } else {
                    val file = File(targetDir, filename)
                    try {
                        assetManager.open(fullAssetPath).use { input ->
                            FileOutputStream(file).use { output -> input.copyTo(output) }
                        }
                    } catch (_: IOException) { }
                }
            }
        }

        copyDir("v1", File(filesDir, "v1"))
        copyDir("v2", File(filesDir, "v2"))
        copyDir("v3", File(filesDir, "v3"))
    }
}
package com.brahmadeo.supertonic.tts.utils

import android.util.LruCache
import java.io.File

/**
 * Small in-memory LRU of finished PCM (16-bit mono) per synthesized item, so jumping back,
 * replaying a sentence or restarting after Stop does not re-run inference.
 *
 * The key covers everything that changes the audio: model, language, voice style (path and
 * file modification time, so an edited custom style is not served stale), steps, sibilance
 * mode, gain and the normalized text. Memory only; cleared on engine reset.
 */
object PcmCache {
    private const val MAX_BYTES = 16 * 1024 * 1024

    private val cache = object : LruCache<String, ByteArray>(MAX_BYTES) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }

    fun key(
        modelKey: String?,
        text: String,
        lang: String,
        stylePath: String,
        steps: Int,
        sibilanceMode: Int,
        gain: Float
    ): String {
        val styleStamp = stylePath.split(';').joinToString(",") { part ->
            try { File(part).lastModified().toString() } catch (_: Exception) { "0" }
        }
        return "${modelKey ?: "?"}|$lang|$stylePath|$styleStamp|$steps|$sibilanceMode|$gain|$text"
    }

    fun get(key: String): ByteArray? = cache.get(key)

    fun put(key: String, pcm: ByteArray) {
        if (pcm.isEmpty() || pcm.size > MAX_BYTES / 4) return
        cache.put(key, pcm)
    }

    fun clear() = cache.evictAll()
}

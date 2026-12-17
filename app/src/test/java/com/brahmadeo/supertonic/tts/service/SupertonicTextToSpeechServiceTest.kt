package com.brahmadeo.supertonic.tts.service

import org.junit.Assert.assertEquals
import org.junit.Test

class SupertonicTextToSpeechServiceTest {

    @Test
    fun normalizeLanguage_estonianIso3DoesNotCollideWithSpanish() {
        assertEquals("et", SupertonicTextToSpeechService.normalizeLanguage("est"))
        assertEquals("et", SupertonicTextToSpeechService.normalizeLanguage("EST"))
        assertEquals("et", SupertonicTextToSpeechService.normalizeLanguage("et"))
        assertEquals("et", SupertonicTextToSpeechService.normalizeLanguage("et-EE"))
        assertEquals("et", SupertonicTextToSpeechService.normalizeLanguage("est_EE"))
    }

    @Test
    fun normalizeLanguage_spanishCodesAndTags() {
        assertEquals("es", SupertonicTextToSpeechService.normalizeLanguage("es"))
        assertEquals("es", SupertonicTextToSpeechService.normalizeLanguage("spa"))
        assertEquals("es", SupertonicTextToSpeechService.normalizeLanguage("es-ES"))
        assertEquals("es", SupertonicTextToSpeechService.normalizeLanguage("es_419"))
    }

    @Test
    fun normalizeLanguage_otherIso2AndIso3Variants() {
        val cases = mapOf(
            "en" to "en", "eng" to "en", "en-US" to "en",
            "ko" to "ko", "kor" to "ko",
            "pt" to "pt", "por" to "pt",
            "fr" to "fr", "fra" to "fr", "fre" to "fr",
            "ja" to "ja", "jpn" to "ja",
            "cs" to "cs", "ces" to "cs", "cze" to "cs",
            "de" to "de", "deu" to "de", "ger" to "de",
            "el" to "el", "ell" to "el", "gre" to "el",
            "nl" to "nl", "nld" to "nl", "dut" to "nl",
            "ro" to "ro", "ron" to "ro", "rum" to "ro",
            "sk" to "sk", "slk" to "sk", "slo" to "sk",
            "sl" to "sl", "slv" to "sl"
        )
        for ((input, expected) in cases) {
            assertEquals("Failed for input: $input", expected, SupertonicTextToSpeechService.normalizeLanguage(input))
        }
    }

    @Test
    fun normalizeLanguage_nullBlankOrUnknownDefaultsToEnglish() {
        assertEquals("en", SupertonicTextToSpeechService.normalizeLanguage(null))
        assertEquals("en", SupertonicTextToSpeechService.normalizeLanguage(""))
        assertEquals("en", SupertonicTextToSpeechService.normalizeLanguage("   "))
        assertEquals("en", SupertonicTextToSpeechService.normalizeLanguage("epo"))
        assertEquals("en", SupertonicTextToSpeechService.normalizeLanguage("xx-YY"))
    }
}

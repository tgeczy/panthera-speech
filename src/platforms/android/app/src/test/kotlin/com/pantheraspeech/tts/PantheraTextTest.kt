package com.pantheraspeech.tts

import org.junit.Assert.*
import org.junit.Test

class PantheraTextTest {
    private fun bytes(text: String, commands: Boolean = false) =
        PantheraText.bytes(SpeechTextOptions.prepare(text, commands, true, "lion"))

    /** panthera-speech#53: what TalkBack hands over while moving by character
     * through an emoji, and what else prepares to nothing.  Sent to the
     * engine, each of the first four held the TTS service for 10.7 s on a
     * phone and ended in ERROR_SYNTHESIS. */
    @Test fun textThatPreparesToNothingIsNotSpeakable() {
        for (text in listOf("\u200D", "\uD83C\uDFFD", "\uFE0F", "[[slnc 10]]", "[[rate 300]] [[volm 0.5]]",
                "\u041F\u0440\u0438\u0432\u0435\u0442", "   ", "\u00A0", "\n\t"))
            assertFalse(text, PantheraText.speakable(bytes(text)))
        assertFalse(PantheraText.speakable(ByteArray(0)))
    }

    @Test fun anythingWithAWordOrACommandInItIsSpeakable() {
        for (text in listOf("a", "Hello there.", "caf\u00E9", "1", "\u2014", "ok \u200D", "\uD83D\uDE00"))
            assertTrue(text, PantheraText.speakable(bytes(text)))
        // With commands accepted a command is the request: a pause is a pause.
        assertTrue(PantheraText.speakable(bytes("[[slnc 500]]", commands = true)))
    }
}

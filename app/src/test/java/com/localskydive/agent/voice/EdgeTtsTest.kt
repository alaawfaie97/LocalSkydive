package com.localskydive.agent.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EdgeTtsTest {

    @Test
    fun edgeDrm_generateSecMsGecV2_matchesReferenceVectorsBitForBit() {
        assertEquals(
            "2CD23A2CA0B2595A-F3C846C370E05F9CC83ACC5F995C5F5D87A4D0F14CE8936A0F902E64099E38A2",
            EdgeTtsDrm.generateSecMsGecV2(1700000000L)
        )
        assertEquals(
            "D9FE1786D5595F4A-E7BEA7E0CBE461C23D3FAA3734508347F35768E9E21FA84B6C48BB4BD7B61E25",
            EdgeTtsDrm.generateSecMsGecV2(1798790000L)
        )
        // 5-minute quantization: timestamps inside the same 300s bucket produce the same token
        assertEquals(
            EdgeTtsDrm.generateSecMsGecV2(1700000000L),
            EdgeTtsDrm.generateSecMsGecV2(1700000099L)
        )
    }

    @Test
    fun edgeDrm_generateMuid_returns32UpperHexChars() {
        val muid = EdgeTtsDrm.generateMuid()
        assertEquals(32, muid.length)
        assertTrue(muid.all { it in '0'..'9' || it in 'A'..'F' })
    }

    @Test
    fun edgeCatalog_normalizesVoices_andReturnsEnglishLabels() {
        assertEquals("en-US-AndrewMultilingualNeural", EdgeTtsCatalog.DEFAULT_VOICE)
        assertEquals("en-US-AndrewMultilingualNeural", EdgeTtsCatalog.normalizeVoice(null))
        assertEquals("en-US-AndrewMultilingualNeural", EdgeTtsCatalog.normalizeVoice("unknown-voice"))
        assertEquals("ar-SY-LaithNeural", EdgeTtsCatalog.normalizeVoice("ar-sy-laithneural"))
        assertEquals(10, EdgeTtsCatalog.VOICES.size)

        assertEquals(
            "Andrew (Multilingual · Male)",
            EdgeTtsCatalog.labelFor("en-US-AndrewMultilingualNeural")
        )
        assertEquals(
            "Emma (Multilingual · Female)",
            EdgeTtsCatalog.labelFor("en-US-EmmaMultilingualNeural")
        )
        assertEquals(
            "Hamed (Saudi Arabic · Male)",
            EdgeTtsCatalog.labelFor("ar-SA-HamedNeural")
        )
        assertEquals(
            "Andrew (Multilingual · Male)",
            EdgeTtsCatalog.labelFor("nonexistent")
        )
    }

    @Test
    fun edgeCatalog_escapesXml_buildsFrames_andExtractsAudioPayload() {
        assertEquals("a &amp; b &lt;c&gt; &quot;d&quot; &apos;e&apos;", EdgeTtsCatalog.escapeXml("a & b <c> \"d\" 'e'"))

        val configFrame = EdgeTtsCatalog.buildSpeechConfigFrame("Thu Jan 01 2027 10:00:00 GMT+0000")
        assertTrue(configFrame.contains("Path:speech.config"))
        assertTrue(configFrame.contains("audio-24khz-48kbitrate-mono-mp3"))

        val ssml = EdgeTtsCatalog.buildSsmlFrame(
            "req1",
            "Thu Jan 01 2027 10:00:00 GMT+0000",
            "en-US-AndrewMultilingualNeural",
            "Hello & welcome"
        )
        assertTrue(ssml.contains("Path:ssml"))
        assertTrue(ssml.contains("X-RequestId:req1"))
        assertTrue(ssml.contains("en-US-AndrewMultilingualNeural"))
        assertTrue(ssml.contains("Hello &amp; welcome"))

        val header = "X-RequestId:abc\r\nContent-Type:audio/mpeg\r\nPath:audio\r\n".toByteArray(Charsets.UTF_8)
        val audioBytes = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x10, 0x20)
        val frame = ByteArray(2 + header.size + audioBytes.size)
        frame[0] = ((header.size ushr 8) and 0xFF).toByte()
        frame[1] = (header.size and 0xFF).toByte()
        System.arraycopy(header, 0, frame, 2, header.size)
        System.arraycopy(audioBytes, 0, frame, 2 + header.size, audioBytes.size)

        val extracted = EdgeTtsCatalog.extractAudioPayload(frame)
        assertNotNull(extracted)
        assertArrayEquals(audioBytes, extracted)

        // Non-audio binary frame returns null
        val turnHeader = "Path:turn.start\r\n".toByteArray(Charsets.UTF_8)
        val turnFrame = ByteArray(2 + turnHeader.size + 2)
        turnFrame[0] = ((turnHeader.size ushr 8) and 0xFF).toByte()
        turnFrame[1] = (turnHeader.size and 0xFF).toByte()
        System.arraycopy(turnHeader, 0, turnFrame, 2, turnHeader.size)
        assertNull(EdgeTtsCatalog.extractAudioPayload(turnFrame))

        // Too-short frame returns null
        assertNull(EdgeTtsCatalog.extractAudioPayload(byteArrayOf()))
        assertNull(EdgeTtsCatalog.extractAudioPayload(byteArrayOf(0x00)))
    }

    @Test
    fun voiceOutModes_policyAndResult_supportEdgeTts() {
        assertEquals(GeminiTtsCatalog.VOICE_OUT_EDGE, GeminiTtsCatalog.normalizeVoiceOutMode("edge_tts"))
        assertEquals(GeminiTtsCatalog.VOICE_OUT_EDGE, GeminiTtsCatalog.normalizeVoiceOutMode("edge"))
        assertEquals(GeminiTtsCatalog.VOICE_OUT_EDGE, GeminiTtsCatalog.normalizeVoiceOutMode("microsoft"))

        val decision = TtsSourcePolicy.decide("edge_tts", true, 0, Long.MAX_VALUE)
        assertFalse(decision.useGemini)
        assertEquals("Mode: Edge TTS (Free)", decision.reason)

        val edgeResult = TtsResult(
            engine = TtsResult.ENGINE_EDGE,
            fallbackReason = null,
            modelLabel = "Andrew (Multilingual · Male) · 120ms"
        )
        assertTrue(edgeResult.usedEdge)
        assertFalse(edgeResult.usedGemini)
        assertEquals("Andrew (Multilingual · Male) · 120ms", edgeResult.modelLabel)
    }
}

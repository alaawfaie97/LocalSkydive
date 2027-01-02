package com.localskydive.agent.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

data class EdgeVoiceOption(
    val shortName: String,
    val label: String,
    val locale: String
)

/**
 * Catalog of free Microsoft Edge Neural TTS voices (no API key required) plus pure JVM-testable helpers.
 */
object EdgeTtsCatalog {
    const val BASE_URL = "speech.platform.bing.com/consumer/speech/synthesize/readaloud"
    const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    const val CHROMIUM_FULL_VERSION = "143.0.3650.75"
    const val CHROMIUM_MAJOR_VERSION = "143"
    const val SEC_MS_GEC_VERSION = "2-$CHROMIUM_FULL_VERSION"
    const val WSS_BASE = "wss://$BASE_URL/edge/v1?TrustedClientToken=$TRUSTED_CLIENT_TOKEN"
    const val ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"
    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/$CHROMIUM_MAJOR_VERSION.0.0.0 Safari/537.36 " +
            "Edg/$CHROMIUM_MAJOR_VERSION.0.0.0"

    const val DEFAULT_VOICE = "en-US-AndrewMultilingualNeural"

    val VOICES: List<EdgeVoiceOption> = listOf(
        EdgeVoiceOption("en-US-AndrewMultilingualNeural", "Andrew (Multilingual · Male)", "en-US"),
        EdgeVoiceOption("en-US-EmmaMultilingualNeural", "Emma (Multilingual · Female)", "en-US"),
        EdgeVoiceOption("ar-SA-HamedNeural", "Hamed (Saudi Arabic · Male)", "ar-SA"),
        EdgeVoiceOption("ar-SA-ZariyahNeural", "Zariyah (Saudi Arabic · Female)", "ar-SA"),
        EdgeVoiceOption("ar-SY-LaithNeural", "Laith (Levantine Arabic · Male)", "ar-SY"),
        EdgeVoiceOption("ar-SY-AmanyNeural", "Amany (Levantine Arabic · Female)", "ar-SY"),
        EdgeVoiceOption("ar-EG-ShakirNeural", "Shakir (Egyptian Arabic · Male)", "ar-EG"),
        EdgeVoiceOption("ar-EG-SalmaNeural", "Salma (Egyptian Arabic · Female)", "ar-EG"),
        EdgeVoiceOption("ar-AE-HamdanNeural", "Hamdan (Emirati Arabic · Male)", "ar-AE"),
        EdgeVoiceOption("ar-AE-FatimaNeural", "Fatima (Emirati Arabic · Female)", "ar-AE")
    )

    fun normalizeVoice(raw: String?): String {
        val v = raw?.trim().orEmpty()
        return VOICES.firstOrNull { it.shortName.equals(v, ignoreCase = true) }?.shortName ?: DEFAULT_VOICE
    }

    fun labelFor(voice: String?): String {
        val n = normalizeVoice(voice)
        return VOICES.firstOrNull { it.shortName == n }?.label ?: n
    }

    fun escapeXml(raw: String): String {
        val sb = StringBuilder(raw.length + 16)
        for (ch in raw) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> if (ch.code >= 0x20 || ch == '\n' || ch == '\r' || ch == '\t') sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun buildSpeechConfigFrame(timestamp: String): String =
        "X-Timestamp:$timestamp\r\n" +
            "Content-Type:application/json; charset=utf-8\r\n" +
            "Path:speech.config\r\n\r\n" +
            "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{" +
            "\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"}," +
            "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n"

    fun buildSsmlFrame(requestId: String, timestamp: String, voiceName: String, text: String): String {
        val voice = normalizeVoice(voiceName)
        val escaped = escapeXml(text.trim())
        val ssml =
            "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
                "<voice name='$voice'><prosody pitch='+0Hz' rate='+0%' volume='+0%'>$escaped</prosody></voice>" +
                "</speak>"
        return "X-RequestId:$requestId\r\n" +
            "Content-Type:application/ssml+xml\r\n" +
            "X-Timestamp:${timestamp}Z\r\n" +
            "Path:ssml\r\n\r\n" +
            ssml
    }

    /** Extracts the MP3 audio payload from an incoming WebSocket binary frame (when `Path:audio`). */
    fun extractAudioPayload(frame: ByteArray): ByteArray? {
        if (frame.size < 2) return null
        val headerLen = ((frame[0].toInt() and 0xFF) shl 8) or (frame[1].toInt() and 0xFF)
        val payloadStart = 2 + headerLen
        if (headerLen <= 0 || payloadStart >= frame.size) return null
        val header = String(frame, 2, headerLen, Charsets.UTF_8)
        if (!header.contains("Path:audio", ignoreCase = true)) return null
        return frame.copyOfRange(payloadStart, frame.size)
    }
}

/**
 * Pure, testable `Sec-MS-GEC` v2 token generator (CS64 + modified SHA-256) matching `rany2/edge-tts`.
 */
object EdgeTtsDrm {
    private const val WIN_EPOCH = 11_644_473_600L
    private const val U32 = 0xFFFF_FFFFL

    @Volatile
    private var clockSkewSeconds: Long = 0L

    private val rng = SecureRandom()

    private val SHA256_INITIAL = longArrayOf(
        0x6A09E667L, 0xBB67AE85L, 0x3C6EF372L, 0xA54FF53AL,
        0x510E527FL, 0x9B05688CL, 0x1F83D9ABL, 0x5BE0CD19L
    )

    private val SHA256_STATE = longArrayOf(
        0xFD9FBEA2L, 0x91243CE7L, 0xBE499094L, 0xCD2E1E0AL,
        0x6C006F49L, 0x04BD35ABL, 0xFEB0A7E4L, 0x03EFFBD2L
    )

    private val SHA256_SCHEDULE = longArrayOf(
        0xEB24BF9EL, 0x1558691FL, 0xA0C09EE2L, 0x0CFA32BAL,
        0xA622EE8CL, 0xD1DD9491L, 0xC0DD25A0L, 0xF9E70AB6L,
        0xF0C31573L, 0x7058CE4EL, 0x7188E606L, 0x00E5AB33L,
        0xD258B060L, 0x72766564L
    )

    private val SHA256_K = longArrayOf(
        0x428A2F98L, 0x71374491L, 0xB5C0FBCFL, 0xE9B5DBA5L,
        0x3956C25BL, 0x59F111F1L, 0x923F82A4L, 0xAB1C5ED5L,
        0xD807AA98L, 0x12835B01L, 0x243185BEL, 0x550C7DC3L,
        0x72BE5D74L, 0x80DEB1FEL, 0x9BDC06A7L, 0xC19BF174L,
        0xE49B69C1L, 0xEFBE4786L, 0x0FC19DC6L, 0x240CA1CCL,
        0x2DE92C6FL, 0x4A7484AAL, 0x5CB0A9DCL, 0x76F988DAL,
        0x983E5152L, 0xA831C66DL, 0xB00327C8L, 0xBF597FC7L,
        0xC6E00BF3L, 0xD5A79147L, 0x06CA6351L, 0x14292967L,
        0x27B70A85L, 0x2E1B2138L, 0x4D2C6DFCL, 0x53380D13L,
        0x650A7354L, 0x766A0ABBL, 0x81C2C92EL, 0x92722C85L,
        0xA2BFE8A1L, 0xA81A664BL, 0xC24B8B70L, 0xC76C51A3L,
        0xD192E819L, 0xD6990624L, 0xF40E3585L, 0x106AA070L,
        0x19A4C116L, 0x1E376C08L, 0x2748774CL, 0x34B0BCB5L,
        0x391C0CB3L, 0x4ED8AA4AL, 0x5B9CCA4FL, 0x682E6FF3L,
        0x748F82EEL, 0x78A5636FL, 0x84C87814L, 0x8CC70208L,
        0x90BEFFFAL, 0xA4506CEBL, 0xBEF9A3F7L, 0xC67178F2L
    )

    private const val SHA256_ADJUSTMENT = 0xC9DC06A7L
    private val SHA256_BLOCK_K = SHA256_K.copyOf().also { it[14] = SHA256_ADJUSTMENT }
    private const val SHA256_SIGMA0_ADJ = 0x059C0B80L
    private const val SHA256_SIGMA1_ADJ = 0x000B92C0L

    private val CS64_COEFF = longArrayOf(
        0xE82E91B1L, 0x44DE24C6L, 0x3BEB65BCL, 0xC89C5933L,
        0x8D1EC211L, 0x314EF5D5L, 0xE92491B1L, 0xF0A5B9D5L,
        0x06064CF3L, 0xDA79FA60L, 0xBED20560L, 0x89F9C9F8L,
        0x35FA38C6L, 0xCB49E3C6L
    )
    private val CS64_OFFSETS = longArrayOf(
        0xB32700D0L, 0x88DFF51DL, 0x29514038L, 0xB328CBDFL,
        0xD405B4D5L, 0x26E55F3CL, 0x607801C6L, 0x82B2C1FBL,
        0xFA51A3DAL, 0x207CC464L, 0x3C3C74F3L, 0xD2D14B61L,
        0xBB04A2C1L, 0xC5626167L
    )
    private const val CS64_FACTOR = 0x82893933L
    private const val CS64_ADJ0 = 0xF2F90B1AL
    private const val CS64_ADJ1 = 0x0B1A0000L

    fun adjustClockSkewFromServerDate(rfcDate: String?): Boolean {
        if (rfcDate.isNullOrBlank()) return false
        return try {
            val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
            val serverSec = (fmt.parse(rfcDate.trim())?.time ?: return false) / 1000L
            val localSec = System.currentTimeMillis() / 1000L + clockSkewSeconds
            clockSkewSeconds += (serverSec - localSec)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun generateMuid(): String {
        val bytes = ByteArray(16)
        rng.nextBytes(bytes)
        return bytesToHexUpper(bytes)
    }

    fun generateSecMsGecV2(unixSeconds: Long? = null): String {
        val sec = unixSeconds ?: (System.currentTimeMillis() / 1000L + clockSkewSeconds)
        var ticks = sec + WIN_EPOCH
        ticks -= Math.floorMod(ticks, 300L)
        val ticks100ns = ticks * 10_000_000L
        val payload = "${ticks100ns}${EdgeTtsCatalog.TRUSTED_CLIENT_TOKEN}".toByteArray(Charsets.US_ASCII)
        val sha = sha256Digest(payload)
        val (w0, w1) = cs64Digest(payload, sha)
        val csBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(w0.toInt())
            .putInt(w1.toInt())
            .array()
        return "${bytesToHexUpper(csBuf)}-${bytesToHexUpper(sha)}"
    }

    private fun rol16(v: Long): Long {
        val x = v and U32
        return (((x shl 16) or (x ushr 16)) and U32)
    }

    private fun rotr32(v: Long, bits: Int): Long {
        val x = v and U32
        return (((x ushr bits) or (x shl (32 - bits))) and U32)
    }

    private fun sigma0(v: Long): Long = (rotr32(v, 7) xor rotr32(v, 18) xor ((v and U32) ushr 3)) and U32
    private fun sigma1(v: Long): Long = (rotr32(v, 17) xor rotr32(v, 19) xor ((v and U32) ushr 10)) and U32

    private fun expandSchedule(words: LongArray, firstWord: Int) {
        for (i in firstWord until 64) {
            words[i] = (sigma1(words[i - 2]) + words[i - 7] + sigma0(words[i - 15]) + words[i - 16]) and U32
        }
    }

    private fun sha256Rounds(state: LongArray, words: LongArray, firstRound: Int): LongArray {
        var a = state[0]; var b = state[1]; var c = state[2]; var d = state[3]
        var e = state[4]; var f = state[5]; var g = state[6]; var h = state[7]
        val k = if (firstRound == 14) SHA256_BLOCK_K else SHA256_K
        for (i in firstRound until 64) {
            val s1 = rotr32(e, 6) xor rotr32(e, 11) xor rotr32(e, 25)
            val ch = (e and f) xor ((e.inv() and U32) and g)
            val t1 = (h + s1 + ch + k[i] + words[i]) and U32
            val s0 = rotr32(a, 2) xor rotr32(a, 13) xor rotr32(a, 22)
            val maj = (a and b) xor (a and c) xor (b and c)
            val t2 = (s0 + maj) and U32
            h = g; g = f; f = e; e = (d + t1) and U32
            d = c; c = b; b = a; a = (t1 + t2) and U32
        }
        return longArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun sha256Init(first7: ByteArray): LongArray {
        val words = LongArray(64)
        words[14] = (((first7[0].toLong() and 0xFFL) shl 16) or
            ((first7[1].toLong() and 0xFFL) shl 8) or
            (first7[2].toLong() and 0xFFL)) and U32
        words[15] = (((first7[3].toLong() and 0xFFL) shl 24) or
            ((first7[4].toLong() and 0xFFL) shl 16) or
            ((first7[5].toLong() and 0xFFL) shl 8) or
            (first7[6].toLong() and 0xFFL)) and U32
        for (i in 16 until 30) {
            var v = SHA256_SCHEDULE[i - 16]
            if (i - 2 >= 14) {
                val s1 = sigma1(words[i - 2])
                v += if (i == 16) (s1 xor SHA256_SIGMA1_ADJ) else s1
            }
            if (i - 7 >= 14) v += words[i - 7]
            if (i - 15 >= 14) {
                val s0 = sigma0(words[i - 15])
                v += if (i == 29) (s0 xor SHA256_SIGMA0_ADJ) else s0
            }
            words[i] = v and U32
        }
        words[30] = (sigma1(words[28]) + words[23] + sigma0(words[15]) + words[14] +
            SHA256_ADJUSTMENT - SHA256_K[14]) and U32
        expandSchedule(words, 31)
        val working = sha256Rounds(SHA256_STATE, words, 14)
        return LongArray(8) { i -> (SHA256_INITIAL[i] + working[i]) and U32 }
    }

    private fun sha256Digest(data: ByteArray): ByteArray {
        require(data.size >= 7) { "Token salt too short" }
        val totalLen = 57L + data.size.toLong()
        val remLen = data.size - 7
        val zeroPad = ((55 - (totalLen % 64)).toInt() + 64) % 64
        val padded = ByteArray(remLen + 1 + zeroPad + 8)
        System.arraycopy(data, 7, padded, 0, remLen)
        padded[remLen] = 0x80.toByte()
        ByteBuffer.wrap(padded, padded.size - 8, 8).order(ByteOrder.BIG_ENDIAN).putLong(totalLen * 8L)

        var state = sha256Init(data.copyOfRange(0, 7))
        val words = LongArray(64)
        var off = 0
        while (off < padded.size) {
            for (i in 0 until 16) {
                val p = off + i * 4
                words[i] = (((padded[p].toLong() and 0xFFL) shl 24) or
                    ((padded[p + 1].toLong() and 0xFFL) shl 16) or
                    ((padded[p + 2].toLong() and 0xFFL) shl 8) or
                    (padded[p + 3].toLong() and 0xFFL)) and U32
            }
            expandSchedule(words, 16)
            val working = sha256Rounds(state, words, 0)
            state = LongArray(8) { i -> (state[i] + working[i]) and U32 }
            off += 64
        }
        val out = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
        for (w in state) out.putInt(w.toInt())
        return out.array()
    }

    private fun wordsLe4Even(data: ByteArray): LongArray {
        val pad = (4 - (data.size % 4)) % 4
        val padded = ByteArray(data.size + pad)
        System.arraycopy(data, 0, padded, 0, data.size)
        val count = padded.size / 4
        val evenCount = if (count % 2 == 1) count + 1 else count
        val out = LongArray(evenCount)
        val bb = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            out[i] = bb.int.toLong() and U32
        }
        return out
    }

    private fun cs64Digest(data: ByteArray, digest: ByteArray): Pair<Long, Long> {
        val bb = ByteBuffer.wrap(digest).order(ByteOrder.LITTLE_ENDIAN)
        val keyA = (bb.int.toLong() and U32) or 1L
        val keyB = (bb.int.toLong() and U32) or 1L
        val factorA = (keyA * CS64_FACTOR) and U32
        val factorB = (keyB * CS64_FACTOR) and U32

        val prefixed = ByteArray(data.size + 1)
        System.arraycopy(data, 0, prefixed, 1, data.size)
        val dataWords = wordsLe4Even(prefixed)

        val total = CS64_COEFF.size + dataWords.size
        val terms = LongArray(total)
        val offsets = LongArray(total)
        for (i in CS64_COEFF.indices) {
            terms[i] = (CS64_COEFF[i] * if (i % 2 == 0) factorA else factorB) and U32
            offsets[i] = CS64_OFFSETS[i]
        }
        for (i in dataWords.indices) {
            val w = dataWords[i]
            var term = (w * if (i % 2 == 0) keyA else keyB) and U32
            var offset = (rol16(w) * if (i % 2 == 0) 0xEF0569FBL else 0xC31713DBL) and U32
            if (i == 0) {
                term = (term + ((CS64_ADJ0 * factorA) and U32)) and U32
                offset = (offset + CS64_ADJ1) and U32
            }
            terms[CS64_COEFF.size + i] = term
            offsets[CS64_COEFF.size + i] = offset
        }

        var swapAcc = 0L
        var swapLast = 0L
        var state = 0L
        var acc = 0L
        var i = 0
        while (i < total) {
            val x = terms[i]
            val y = terms[i + 1]
            var t = rol16((offsets[i] + x) and U32)
            var q = (t * 0x76F50F34L) and U32
            swapAcc = (swapAcc + ((rol16(q) * 0xC3EFEA97L + q) and U32)) and U32
            t = rol16((offsets[i + 1] + y) and U32)
            q = (t * 0x1881CE3CL) and U32
            swapLast = (rol16(q) * 0x35BD1EC9L + q) and U32
            swapAcc = (swapAcc + swapLast) and U32

            state = (state * keyA + x) and U32
            state = (rol16(state) * 0xCF98B111L) and U32
            state = (rol16(state) * 0x87085B9FL) and U32
            state = (rol16(state) * 0x12CEB96DL) and U32
            state = (rol16(state) * 0x257E1D83L) and U32
            acc = (acc + state) and U32
            t = (state * keyB + y) and U32
            t = (rol16(t) * 0xA27416F5L) and U32
            t = (rol16(t) * 0xD38396FFL) and U32
            state = (rol16((rol16(t) * 0x7C932B89L) and U32) * 0xBFA49F69L) and U32
            acc = (acc + state) and U32
            i += 2
        }
        return Pair((swapLast xor state) and U32, (swapAcc xor acc) and U32)
    }

    private fun bytesToHexUpper(bytes: ByteArray): String {
        val hex = "0123456789ABCDEF"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }
}

/**
 * Free Microsoft Edge Neural TTS client (OkHttp WebSocket + Sec-MS-GEC v2) with MediaPlayer playback,
 * immediate cancellation, and automatic clock-skew retry on HTTP 403.
 */
class EdgeTtsClient(private val context: Context) {

    private val appContext: Context = context.applicationContext
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    private val generation = AtomicInteger(0)

    @Volatile
    private var activeSocket: WebSocket? = null

    @Volatile
    private var activePlayer: MediaPlayer? = null

    fun speak(text: String, voiceName: String = EdgeTtsCatalog.DEFAULT_VOICE): Result<Long> {
        val clean = text.trim().take(MAX_TEXT_CHARS)
        if (clean.isBlank()) return Result.failure(IllegalArgumentException("Empty text"))

        val myGen = generation.incrementAndGet()
        stopActive()
        val startedAt = System.currentTimeMillis()
        val voice = EdgeTtsCatalog.normalizeVoice(voiceName)

        var mp3Res = fetchMp3(clean, voice, myGen)
        if (mp3Res.isFailure && generation.get() == myGen) {
            val err = mp3Res.exceptionOrNull()
            if (err is ClockSkewRetryException) {
                mp3Res = fetchMp3(clean, voice, myGen)
            }
        }
        val mp3 = mp3Res.getOrElse { return Result.failure(it) }
        if (generation.get() != myGen) return Result.failure(IllegalStateException("Speech cancelled"))
        if (mp3.isEmpty()) return Result.failure(IllegalStateException("Empty audio response from Edge TTS"))

        val playErr = playMp3Blocking(mp3, myGen)
        if (playErr != null) return Result.failure(playErr)
        return Result.success((System.currentTimeMillis() - startedAt).coerceAtLeast(1L))
    }

    fun stop() {
        generation.incrementAndGet()
        stopActive()
    }

    private class ClockSkewRetryException(msg: String) : Exception(msg)

    private fun fetchMp3(text: String, voice: String, myGen: Int): Result<ByteArray> {
        val connId = UUID.randomUUID().toString().replace("-", "")
        val reqId = UUID.randomUUID().toString().replace("-", "")
        val token = EdgeTtsDrm.generateSecMsGecV2()
        val url = "${EdgeTtsCatalog.WSS_BASE}&ConnectionId=$connId&Sec-MS-GEC=$token&Sec-MS-GEC-Version=${EdgeTtsCatalog.SEC_MS_GEC_VERSION}"

        val req = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", EdgeTtsCatalog.ORIGIN)
            .header("User-Agent", EdgeTtsCatalog.USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", "muid=${EdgeTtsDrm.generateMuid()};")
            .build()

        val audioOut = ByteArrayOutputStream(32 * 1024)
        val latch = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)

        val ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (generation.get() != myGen) {
                    webSocket.cancel()
                    latch.countDown()
                    return
                }
                val ts = rfcTimestamp()
                webSocket.send(EdgeTtsCatalog.buildSpeechConfigFrame(ts))
                webSocket.send(EdgeTtsCatalog.buildSsmlFrame(reqId, ts, voice, text))
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (generation.get() != myGen) {
                    webSocket.cancel()
                    latch.countDown()
                    return
                }
                val payload = EdgeTtsCatalog.extractAudioPayload(bytes.toByteArray())
                if (payload != null && payload.isNotEmpty()) {
                    synchronized(audioOut) { audioOut.write(payload) }
                }
            }

            override fun onMessage(webSocket: WebSocket, textMsg: String) {
                if (textMsg.contains("Path:turn.end", ignoreCase = true)) {
                    webSocket.close(1000, "done")
                    latch.countDown()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                latch.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code ?: 0
                if (code == 403 && EdgeTtsDrm.adjustClockSkewFromServerDate(response?.header("Date"))) {
                    failure.compareAndSet(null, ClockSkewRetryException("HTTP 403 — retrying with synced clock"))
                } else {
                    val msg = if (code > 0) "Edge TTS HTTP $code" else (t.message ?: t.javaClass.simpleName)
                    failure.compareAndSet(null, IllegalStateException(msg, t))
                }
                latch.countDown()
            }
        })
        activeSocket = ws

        val completed = try {
            latch.await(16, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (activeSocket === ws) activeSocket = null
        if (!completed) {
            ws.cancel()
            return Result.failure(IllegalStateException("Edge TTS timed out"))
        }
        failure.get()?.let { return Result.failure(it) }
        val data = synchronized(audioOut) { audioOut.toByteArray() }
        return Result.success(data)
    }

    private fun playMp3Blocking(mp3: ByteArray, myGen: Int): Throwable? {
        val tmp = try {
            File.createTempFile("edge_tts_", ".mp3", appContext.cacheDir).apply {
                writeBytes(mp3)
            }
        } catch (t: Throwable) {
            return t
        }

        val done = CountDownLatch(1)
        val playErr = AtomicReference<Throwable?>(null)
        val mp = MediaPlayer()
        activePlayer = mp
        return try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(tmp.absolutePath)
            mp.setOnCompletionListener { done.countDown() }
            mp.setOnErrorListener { _, what, extra ->
                playErr.compareAndSet(null, IllegalStateException("MediaPlayer error $what/$extra"))
                done.countDown()
                true
            }
            mp.prepare()
            if (generation.get() != myGen) return IllegalStateException("Speech cancelled")
            mp.start()
            done.await(45, TimeUnit.SECONDS)
            playErr.get()
        } catch (t: Throwable) {
            t
        } finally {
            if (activePlayer === mp) activePlayer = null
            try {
                if (mp.isPlaying) mp.stop()
            } catch (_: Throwable) {
            }
            try {
                mp.release()
            } catch (_: Throwable) {
            }
            try {
                tmp.delete()
            } catch (_: Throwable) {
            }
        }
    }

    private fun stopActive() {
        val ws = activeSocket
        activeSocket = null
        try {
            ws?.cancel()
        } catch (_: Throwable) {
        }
        val mp = activePlayer
        activePlayer = null
        if (mp != null) {
            try {
                if (mp.isPlaying) mp.stop()
            } catch (_: Throwable) {
            }
            try {
                mp.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun rfcTimestamp(): String {
        val fmt = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    companion object {
        const val MAX_TEXT_CHARS = 320
    }
}

package com.localskydive.agent.ocr

import com.localskydive.agent.accessibility.OcrTextBox
import com.localskydive.agent.engine.LocalVlmClient
import com.localskydive.agent.engine.SpeculativePlanner
import com.localskydive.agent.engine.StepReviewPolicy
import com.localskydive.agent.engine.VlmAction
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DocumentAndOcrEngineTest {

    @Test
    fun ocrCatalog_containsVerifiedNuqtaAndPpOcrV5Packs() {
        assertEquals(2, OcrEngineCatalog.allPacks.size)
        assertEquals(2, OcrEngineCatalog.NUQTA_0_8B.files.size)
        assertTrue(OcrEngineCatalog.NUQTA_0_8B.files.any { it.fileName == OcrEngineCatalog.NUQTA_MODEL_FILE })
        assertTrue(OcrEngineCatalog.NUQTA_0_8B.files.any { it.fileName == OcrEngineCatalog.NUQTA_MMPROJ_FILE })

        assertEquals(3, OcrEngineCatalog.PP_OCRV5_ARABIC_ONNX.files.size)
        assertTrue(OcrEngineCatalog.PP_OCRV5_ARABIC_ONNX.files.any { it.fileName == OcrEngineCatalog.PPOCR_DET_FILE })
        assertTrue(OcrEngineCatalog.PP_OCRV5_ARABIC_ONNX.files.any { it.fileName == OcrEngineCatalog.PPOCR_REC_FILE })
        assertTrue(OcrEngineCatalog.PP_OCRV5_ARABIC_ONNX.files.any { it.fileName == OcrEngineCatalog.PPOCR_DICT_YML_FILE })

        assertTrue(OcrEngineCatalog.nuqtaPromptForMode("id").contains("MRZ"))
        assertTrue(OcrEngineCatalog.nuqtaPromptForMode("document").contains("Arabic"))
    }

    @Test
    fun ppOcrV5Codec_parsesYamlDict_decodesCtcWithArabicRtl_andExtractsBoxes() {
        val sampleYaml = """
            PostProcess:
              name: CTCLabelDecode
              character_dict:
              - '!'
              - ''''
              - '0'
              - '2'
              - '6'
              - A
              - B
              - ا
              - ب
              - ح
              - ر
              - م
            NextSection:
              foo: bar
        """.trimIndent()

        val dict = PpOcrV5Codec.parseCharacterDictFromYaml(sampleYaml)
        assertEquals("!", dict[0])
        assertEquals("'", dict[1])
        assertEquals("0", dict[2])
        assertEquals(" ", dict.last())

        // Visual left-to-right CTC for Arabic "مرحبا 2026" is "2026 ابحرم"
        val visualFixed = PpOcrV5Codec.fixArabicVisualOrder("2026 ابحرم")
        assertEquals("مرحبا 2026", visualFixed)
        assertEquals("Hello 2026", PpOcrV5Codec.fixArabicVisualOrder("Hello 2026"))

        // CTC decode test: blank=0, A=6, B=7 (1-based) -> [0, 6, 6, 0, 7] => "AB"
        val vocab = dict.size + 1
        val T = 5
        val logits = FloatArray(T * vocab) { 0.01f }
        logits[0 * vocab + 0] = 0.99f
        logits[1 * vocab + 6] = 0.95f
        logits[2 * vocab + 6] = 0.90f
        logits[3 * vocab + 0] = 0.99f
        logits[4 * vocab + 7] = 0.85f
        val (decoded, conf) = PpOcrV5Codec.decodeCtc(logits, T, vocab, dict)
        assertEquals("AB", decoded)
        assertTrue("conf=$conf", conf > 0.8f)

        // DBNet connected-component box extraction on a 40x20 map with one 10x6 high-prob patch
        val mapW = 40; val mapH = 20
        val prob = FloatArray(mapW * mapH) { 0.05f }
        for (y in 5 until 11) {
            for (x in 10 until 20) {
                prob[y * mapW + x] = 0.88f
            }
        }
        val boxes = PpOcrV5Codec.extractBoxes(prob, mapW, mapH, origW = 400, origH = 200)
        assertEquals(1, boxes.size)
        assertTrue(boxes[0].left < 110 && boxes[0].right > 190)
        assertTrue(boxes[0].top < 60 && boxes[0].bottom > 100)

        // Formatting with coords
        val formatted = PpOcrV5Codec.formatBoxesAsText(
            listOf(
                OcrTextBox("Hello", 0.9f, 10, 10, 100, 40),
                OcrTextBox("World", 0.9f, 120, 12, 220, 42)
            ),
            includeCoords = true
        )
        assertTrue(formatted, formatted.contains("\"Hello\" @(55,25)"))
        assertTrue(formatted, formatted.contains("\"World\" @(170,27)"))
    }

    @Test
    fun documentTextHelper_extractsDocxXml_detectsScannedPdf_andResolvesLatestFiles() {
        val docxXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                <w:p><w:r><w:t>فاتورة رقم 104 &amp; الضريبة</w:t></w:r></w:p>
                <w:tbl><w:tr><w:tc><w:p><w:r><w:t>الصنف</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>السعر</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
              </w:body>
            </w:document>
        """.trimIndent()
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("word/document.xml"))
            zos.write(docxXml.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val extracted = DocumentTextHelper.extractDocxText(ByteArrayInputStream(baos.toByteArray()))
        assertTrue(extracted, extracted.contains("فاتورة رقم 104 & الضريبة"))
        assertTrue(extracted, extracted.contains("الصنف | السعر"))

        assertTrue(DocumentTextHelper.needsOcrFallback("", 1))
        assertTrue(DocumentTextHelper.needsOcrFallback("\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD", 1))
        assertFalse(DocumentTextHelper.needsOcrFallback("Job Title: Microsoft Dynamics 365 Senior Consultant in Riyadh Saudi Arabia", 1))

        val entries = listOf(
            DownloadFileEntry("photo.jpg", "/sdcard/Download/photo.jpg", 1024, 3000L),
            DownloadFileEntry("JD_Dynamics.pdf", "/sdcard/Download/JD_Dynamics.pdf", 443_000, 2000L),
            DownloadFileEntry("report.docx", "/sdcard/Download/report.docx", 50_000, 1000L)
        )
        assertEquals("JD_Dynamics.pdf", DocumentTextHelper.resolveEntry(entries, "latest pdf")?.name)
        assertEquals("JD_Dynamics.pdf", DocumentTextHelper.resolveEntry(entries, "اخر pdf")?.name)
        assertEquals("photo.jpg", DocumentTextHelper.resolveEntry(entries, "آخر صورة")?.name)
        assertEquals("report.docx", DocumentTextHelper.resolveEntry(entries, "report")?.name)
    }

    @Test
    fun deepSeekFilesClient_sendsPurposeBeforeFile_andReferencesFileIdInChat() {
        assertTrue(DeepSeekFilesClient.isDirectDeepSeekBase("https://api.deepseek.com/v1"))
        assertFalse(DeepSeekFilesClient.isDirectDeepSeekBase("https://ai-gateway.vercel.sh/v1"))
        assertEquals(DeepSeekFilesClient.PURPOSE_USER_DATA, DeepSeekFilesClient.selectPurpose("sheet.xlsx", richLayout = true))
        assertEquals(DeepSeekFilesClient.PURPOSE_TEXT, DeepSeekFilesClient.selectPurpose("contract.pdf", richLayout = false))
        assertEquals(DeepSeekFilesClient.PURPOSE_RICH_LAYOUT, DeepSeekFilesClient.selectPurpose("charts.pdf", richLayout = true))
        assertEquals("https://api.deepseek.com/files", DeepSeekFilesClient.filesEndpoint("https://api.deepseek.com/v1"))

        val recordedBodies = CopyOnWriteArrayList<Pair<String, String>>()
        TinyStubServer { path, body, send ->
            recordedBodies.add(path to body)
            if (path.endsWith("/files")) {
                send(
                    200,
                    """{"id":"file-api-test123","object":"file","bytes":12,"created_at":1762790000,"filename":"test.pdf","purpose":"text_recognition"}"""
                )
            } else {
                send(
                    200,
                    JSONObject()
                        .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", "النص المستخرج: مرحباً"))))
                        .toString()
                )
            }
        }.use { server ->
            val tmp = File.createTempFile("ds_test_", ".pdf")
            tmp.writeText("%PDF-1.4 dummy")
            try {
                val client = DeepSeekFilesClient()
                val res = runBlocking {
                    client.uploadAndQuery(
                        baseUrl = server.baseUrl,
                        apiKey = "sk-test",
                        modelName = "deepseek-flash",
                        file = tmp,
                        question = "استخرج النص",
                        richLayout = false
                    )
                }
                assertTrue("error=${res.error}", res.ok)
                assertEquals("file-api-test123", res.fileId)
                assertEquals("النص المستخرج: مرحباً", res.answer)
                assertEquals(2, recordedBodies.size)
                val uploadBody = recordedBodies[0].second
                val purposeIdx = uploadBody.indexOf("name=\"purpose\"")
                val fileIdx = uploadBody.indexOf("name=\"file\"")
                assertTrue("purpose field must appear BEFORE file field!", purposeIdx in 0 until fileIdx)

                val chatJson = JSONObject(recordedBodies[1].second)
                val userContent = chatJson.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
                assertEquals("file", userContent.getJSONObject(0).getString("type"))
                assertEquals("file-api-test123", userContent.getJSONObject(0).getString("file_id"))
            } finally {
                tmp.delete()
            }
        }
    }

    @Test
    fun vlmParser_parsesListDownloadsReadDocumentAndOcrScreen() {
        val client = LocalVlmClient()
        val ld = client.parseActionJson("""{"action":"list_downloads","ext":"pdf","reason":"find latest pdf"}""", 1440, 3120)
        assertTrue(ld is VlmAction.ListDownloads)
        assertEquals("pdf", (ld as VlmAction.ListDownloads).ext)
        assertTrue(SpeculativePlanner.isScreenIndependentAction(ld))
        assertEquals("list_downloads", StepReviewPolicy.policyKindOf(ld))

        val rd = client.parseActionJson("""{"action":"read_pdf","file":"latest pdf","max_pages":8,"rich_layout":true,"engine":"nuqta","reason":"extract"}""", 1440, 3120)
        assertTrue(rd is VlmAction.ReadDocument)
        rd as VlmAction.ReadDocument
        assertEquals("latest pdf", rd.file)
        assertEquals(8, rd.maxPages)
        assertTrue(rd.richLayout)
        assertEquals("nuqta", rd.engine)
        assertTrue(SpeculativePlanner.isScreenIndependentAction(rd))
        assertEquals("read_document", StepReviewPolicy.policyKindOf(rd))

        val ocr = client.parseActionJson("""{"action":"ocr_screen","engine":"onnx","mode":"screen","reason":"read buttons"}""", 1440, 3120)
        assertTrue(ocr is VlmAction.OcrScreen)
        ocr as VlmAction.OcrScreen
        assertEquals("onnx", ocr.engine)
        assertEquals("screen", ocr.mode)
        assertFalse(SpeculativePlanner.isScreenIndependentAction(ocr))
        assertEquals("ocr_screen", StepReviewPolicy.policyKindOf(ocr))
    }

    @Test
    fun documentLoopRegression_latestKeywordResolution_fullHistoryCap_saveTo_andDeepSeekEndOfThinking() {
        // 1. "latest cv pdf" and "latest cv" must match the CV, NOT newer non-CV files!
        val entries = listOf(
            DownloadFileEntry("benchmark_report.md", "/sdcard/Download/benchmark_report.md", 1024, 5000L),
            DownloadFileEntry("JD Microsoft Dynamics 365.pdf", "/sdcard/Download/JD Microsoft Dynamics 365.pdf", 432_000, 4000L),
            DownloadFileEntry("Alex_Carter_CV_Solution_Architect_v3.pdf", "/sdcard/Download/Alex_Carter_CV_Solution_Architect_v3.pdf", 158_000, 3000L)
        )
        assertEquals("Alex_Carter_CV_Solution_Architect_v3.pdf", DocumentTextHelper.resolveEntry(entries, "latest cv pdf")?.name)
        assertEquals("Alex_Carter_CV_Solution_Architect_v3.pdf", DocumentTextHelper.resolveEntry(entries, "latest cv")?.name)
        assertEquals("Alex_Carter_CV_Solution_Architect_v3.pdf", DocumentTextHelper.resolveEntry(entries, "آخر cv")?.name)
        assertEquals("JD Microsoft Dynamics 365.pdf", DocumentTextHelper.resolveEntry(entries, "latest pdf")?.name)

        // 2. deriveTextOutputFilename handles "auto" and custom names cleanly
        assertEquals(
            "Alex_Carter_CV_Solution_Architect_v3_text.txt",
            DocumentTextHelper.deriveTextOutputFilename("Alex_Carter_CV_Solution_Architect_v3.pdf", "auto")
        )
        assertEquals(
            "cv_extracted.txt",
            DocumentTextHelper.deriveTextOutputFilename("Alex_Carter_CV_Solution_Architect_v3.pdf", "cv_extracted")
        )

        val client = LocalVlmClient()

        // 3. Latest read_document output (6,500 chars) must NOT be truncated at 2,200 chars!
        val fullCv = "Tool(read_document 'Alex_Carter_CV_Solution_Architect_v3.pdf') => " +
            "ALEX CARTER\n" + "EXPERIENCE LINE\n".repeat(400) + "END_OF_PAGE_2_MARKER"
        assertTrue(fullCv.length > 6000)
        val histBlock = client.buildHistoryPromptBlock(listOf("Tool(list_downloads) => ok", fullCv), hasStepSummaries = false)
        assertTrue("Full CV must remain intact in latest history entry", histBlock.contains("END_OF_PAGE_2_MARKER"))
        assertFalse("Latest entry must never claim older entry trimmed", histBlock.contains("older entry trimmed"))

        // 4. DeepSeek <｜end▁of▁thinking｜> draft self-correction + save_to parsing (exact trace step 18 repro)
        val deepSeekSelfCorrected = """
            {"action":"read_document","file":"latest pdf","reason":"draft"}
            Wait — "latest pdf" would be the newest PDF (JD Microsoft...). I must specify the CV file and save it.<｜end▁of▁thinking｜>
            {"action":"read_document","file":"Alex_Carter_CV_Solution_Architect_v3.pdf","save_to":"Alex_CV_text.txt","max_pages":10,"reason":"extract and save"}
        """.trimIndent()
        val parsed = client.parseActionJson(deepSeekSelfCorrected, 1440, 3120)
        assertTrue(parsed is VlmAction.ReadDocument)
        parsed as VlmAction.ReadDocument
        assertEquals("Alex_Carter_CV_Solution_Architect_v3.pdf", parsed.file)
        assertEquals("Alex_CV_text.txt", parsed.saveTo)
        assertEquals(10, parsed.maxPages)
    }

    private class TinyStubServer(
        private val handler: (path: String, body: String, send: (Int, String) -> Unit) -> Unit
    ) : Closeable {
        private val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()
        val baseUrl: String get() = "http://127.0.0.1:${server.localPort}/v1"

        init {
            pool.execute {
                while (!server.isClosed) {
                    try {
                        val s = server.accept()
                        pool.execute { handle(s) }
                    } catch (_: Exception) {
                        break
                    }
                }
            }
        }

        private fun handle(socket: Socket) {
            socket.use { s ->
                s.soTimeout = 5000
                val inp = s.getInputStream()
                val req = readHttp(inp) ?: return
                handler(req.first, req.second) { code, respBody ->
                    val bytes = respBody.toByteArray(Charsets.UTF_8)
                    val head = "HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    val out = s.getOutputStream()
                    out.write(head.toByteArray(Charsets.US_ASCII))
                    out.write(bytes)
                    out.flush()
                }
            }
        }

        private fun readHttp(inp: InputStream): Pair<String, String>? {
            val head = StringBuilder()
            while (true) {
                val b = inp.read()
                if (b < 0) return null
                head.append(b.toChar())
                if (head.endsWith("\r\n\r\n")) break
            }
            val lines = head.toString().split("\r\n").filter { it.isNotEmpty() }
            val path = lines.firstOrNull()?.split(" ")?.getOrNull(1) ?: "/"
            var len = 0
            for (l in lines.drop(1)) {
                val i = l.indexOf(':')
                if (i > 0 && l.substring(0, i).trim().equals("content-length", ignoreCase = true)) {
                    len = l.substring(i + 1).trim().toIntOrNull() ?: 0
                }
            }
            val buf = ByteArray(len)
            var off = 0
            while (off < len) {
                val n = inp.read(buf, off, len - off)
                if (n < 0) break
                off += n
            }
            return path to String(buf, 0, off, Charsets.UTF_8)
        }

        override fun close() {
            runCatching { server.close() }
            pool.shutdownNow()
        }
    }
}

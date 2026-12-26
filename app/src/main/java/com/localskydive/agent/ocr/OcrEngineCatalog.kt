package com.localskydive.agent.ocr

/**
 * Downloadable file descriptor for an on-device OCR engine pack.
 */
data class OcrPackFile(
    val fileName: String,
    val url: String,
    val minBytes: Long
)

data class OcrEnginePack(
    val id: String,
    val displayName: String,
    val subtitleAr: String,
    val approxSizeLabel: String,
    val files: List<OcrPackFile>
)

/**
 * Verified HuggingFace model packs for LocalSkydive's on-device Arabic+English OCR & Document engine:
 *  1) Nuqta-Arabic-OCR-0.8B (Qwen3.5-0.8B GGUF + mmproj, ~730 MB) — #1 Arabic+English/Tables/Tashkeel
 *     runs natively on bundled libllama_server.so + libmtmd.so on dedicated port 8082.
 *  2) PP-OCRv5 Mobile Arabic+English ONNX (det + arabic rec + inference.yml dict, ~12.2 MB) —
 *     ultra-fast (~150ms) bounding-box OCR on bundled libonnxruntime.so, powers both `ocr_screen`
 *     and `UnlabeledNodeOcr` button-coordinate grounding!
 */
object OcrEngineCatalog {
    const val NUQTA_PORT = 8082
    const val NUQTA_MODEL_FILE = "nuqta-ocr-0.8b-Q4_K_M.gguf"
    const val NUQTA_MMPROJ_FILE = "nuqta-ocr-0.8b-mmproj-f16.gguf"

    const val PPOCR_DET_FILE = "PP-OCRv5_mobile_det.onnx"
    const val PPOCR_REC_FILE = "arabic_PP-OCRv5_mobile_rec.onnx"
    const val PPOCR_DICT_YML_FILE = "arabic_PP-OCRv5_rec_inference.yml"

    val NUQTA_0_8B = OcrEnginePack(
        id = "nuqta_ocr_0_8b",
        displayName = "Nuqta-Arabic-OCR 0.8B (GGUF · Qwen3.5)",
        subtitleAr = "الأول للعربي والإنجليزي والجداول والفواتير والتشكيل أوفلاين (Markdown + HTML)",
        approxSizeLabel = "~730 MB",
        files = listOf(
            OcrPackFile(
                fileName = NUQTA_MMPROJ_FILE,
                url = "https://huggingface.co/SalahALHaismawi/Nuqta-Arabic-OCR-0.8B-GGUF/resolve/main/nuqta-ocr-0.8b-mmproj-f16.gguf",
                minBytes = 50_000_000L
            ),
            OcrPackFile(
                fileName = NUQTA_MODEL_FILE,
                url = "https://huggingface.co/SalahALHaismawi/Nuqta-Arabic-OCR-0.8B-GGUF/resolve/main/nuqta-ocr-0.8b-Q4_K_M.gguf",
                minBytes = 200_000_000L
            )
        )
    )

    val PP_OCRV5_ARABIC_ONNX = OcrEnginePack(
        id = "pp_ocrv5_arabic_onnx",
        displayName = "PP-OCRv5 Arabic+English (ONNX)",
        subtitleAr = "فائق السرعة (~150ms) مع إحداثيات (x,y) للأزرار المجهولة على الشاشة والصور",
        approxSizeLabel = "~12.2 MB",
        files = listOf(
            OcrPackFile(
                fileName = PPOCR_DICT_YML_FILE,
                url = "https://huggingface.co/PaddlePaddle/arabic_PP-OCRv5_mobile_rec_onnx/resolve/main/inference.yml",
                minBytes = 1_000L
            ),
            OcrPackFile(
                fileName = PPOCR_DET_FILE,
                url = "https://huggingface.co/PaddlePaddle/PP-OCRv5_mobile_det_onnx/resolve/main/inference.onnx",
                minBytes = 1_000_000L
            ),
            OcrPackFile(
                fileName = PPOCR_REC_FILE,
                url = "https://huggingface.co/PaddlePaddle/arabic_PP-OCRv5_mobile_rec_onnx/resolve/main/inference.onnx",
                minBytes = 2_000_000L
            )
        )
    )

    val allPacks: List<OcrEnginePack> = listOf(NUQTA_0_8B, PP_OCRV5_ARABIC_ONNX)

    fun byId(id: String): OcrEnginePack? = allPacks.firstOrNull { it.id == id }

    fun nuqtaPromptForMode(mode: String): String = when (mode.trim().lowercase()) {
        "id", "passport", "mrz", "card" ->
            "Extract all text and fields from this ID card or passport accurately (Arabic and English, including MRZ lines if present) in structured Markdown."
        "screen", "ui" ->
            "Transcribe all visible Arabic and English text in this phone screen accurately in reading order without adding explanations."
        else ->
            "Transcribe all Arabic and English text in this document image accurately as written. Preserve tables as Markdown or HTML tables and keep only visible diacritics (tashkeel)."
    }
}

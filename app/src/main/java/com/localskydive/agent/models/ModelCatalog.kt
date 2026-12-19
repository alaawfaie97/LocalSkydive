package com.localskydive.agent.models

import android.app.ActivityManager
import android.content.Context
import android.os.Build

data class ModelPreset(
    val id: String,
    val displayName: String,
    val subtitle: String,
    val modelAlias: String,
    val modelFileName: String,
    val modelUrl: String,
    val mmprojFileName: String,
    val mmprojUrl: String,
    val approxSizeLabel: String
)

data class DeviceRecommendation(
    val deviceSummary: String,
    val totalRamGb: Int,
    val isSnapdragon: Boolean,
    val recommendedPreset: ModelPreset
)

object ModelCatalog {

    val SICO_GUI_4B_Q4_0 = ModelPreset(
        id = "sico_gui_4b_q4_0",
        displayName = "Sico-GUI-4B (Q4_0 + Vision)",
        subtitle = "Best for Snapdragon Flagships & Qualcomm Hexagon NPU",
        modelAlias = "sico-gui-4b",
        modelFileName = "Sico-GUI-4B-Q4_0.gguf",
        modelUrl = "https://huggingface.co/bartowski/Sico-GUI-4B-GGUF/resolve/main/Sico-GUI-4B-Q4_0.gguf",
        mmprojFileName = "mmproj-Sico-GUI-4B-f16.gguf",
        mmprojUrl = "https://huggingface.co/bartowski/Sico-GUI-4B-GGUF/resolve/main/mmproj-Sico-GUI-4B-f16.gguf",
        approxSizeLabel = "~3.2 GB"
    )

    val SICO_GUI_4B_IQ4_NL = ModelPreset(
        id = "sico_gui_4b_iq4_nl",
        displayName = "Sico-GUI-4B (IQ4_NL + Vision)",
        subtitle = "Slightly higher accuracy — supports Hexagon NPU & CPU",
        modelAlias = "sico-gui-4b",
        modelFileName = "Sico-GUI-4B-IQ4_NL.gguf",
        modelUrl = "https://huggingface.co/bartowski/Sico-GUI-4B-GGUF/resolve/main/Sico-GUI-4B-IQ4_NL.gguf",
        mmprojFileName = "mmproj-Sico-GUI-4B-f16.gguf",
        mmprojUrl = "https://huggingface.co/bartowski/Sico-GUI-4B-GGUF/resolve/main/mmproj-Sico-GUI-4B-f16.gguf",
        approxSizeLabel = "~3.3 GB"
    )

    val SICO_GUI_2B_Q4_K_M = ModelPreset(
        id = "sico_gui_2b_q4_k_m",
        displayName = "Sico-GUI-2B (Q4_K_M + Vision Q8)",
        subtitle = "Ultra-fast on NPU — lightweight for everyday tasks",
        modelAlias = "sico-gui-2b",
        modelFileName = "Sico-GUI-2B.Q4_K_M.gguf",
        modelUrl = "https://huggingface.co/mradermacher/Sico-GUI-2B-GGUF/resolve/main/Sico-GUI-2B.Q4_K_M.gguf",
        mmprojFileName = "Sico-GUI-2B.mmproj-Q8_0.gguf",
        mmprojUrl = "https://huggingface.co/mradermacher/Sico-GUI-2B-GGUF/resolve/main/Sico-GUI-2B.mmproj-Q8_0.gguf",
        approxSizeLabel = "~1.8 GB"
    )

    val SICO_GUI_9B_Q4_0 = ModelPreset(
        id = "sico_gui_9b_q4_0",
        displayName = "Sico-GUI-9B (Q4_0 + Vision BF16)",
        subtitle = "High accuracy for complex tasks (12GB+ RAM devices)",
        modelAlias = "sico-gui-9b",
        modelFileName = "Sico-GUI-9B-Q4_0.gguf",
        modelUrl = "https://huggingface.co/bartowski/Sico-GUI-9B-GGUF/resolve/main/Sico-GUI-9B-Q4_0.gguf",
        mmprojFileName = "mmproj-Sico-GUI-9B-bf16.gguf",
        mmprojUrl = "https://huggingface.co/bartowski/Sico-GUI-9B-GGUF/resolve/main/mmproj-Sico-GUI-9B-bf16.gguf",
        approxSizeLabel = "~6.2 GB"
    )

    val GELAB_ZERO_4B_Q4_0 = ModelPreset(
        id = "gelab_zero_4b_q4_0",
        displayName = "GELab-Zero-4B (Q4_0 + Vision F16)",
        subtitle = "Open StepFun (Apache-2.0) mobile GUI agent model",
        modelAlias = "gelab-zero-4b",
        modelFileName = "stepfun-ai_GELab-Zero-4B-preview-Q4_0.gguf",
        modelUrl = "https://huggingface.co/bartowski/stepfun-ai_GELab-Zero-4B-preview-GGUF/resolve/main/stepfun-ai_GELab-Zero-4B-preview-Q4_0.gguf",
        mmprojFileName = "mmproj-stepfun-ai_GELab-Zero-4B-preview-f16.gguf",
        mmprojUrl = "https://huggingface.co/bartowski/stepfun-ai_GELab-Zero-4B-preview-GGUF/resolve/main/mmproj-stepfun-ai_GELab-Zero-4B-preview-f16.gguf",
        approxSizeLabel = "~3.1 GB"
    )

    val UI_TARS_15_7B_Q4_K_M = ModelPreset(
        id = "ui_tars_15_7b_q4_k_m",
        displayName = "UI-TARS-1.5-7B (Q4_K_M + Vision Q8)",
        subtitle = "Advanced ByteDance UI automation & grounding model",
        modelAlias = "ui-tars-1.5-7b",
        modelFileName = "UI-TARS-1.5-7B.Q4_K_M.gguf",
        modelUrl = "https://huggingface.co/mradermacher/UI-TARS-1.5-7B-GGUF/resolve/main/UI-TARS-1.5-7B.Q4_K_M.gguf",
        mmprojFileName = "UI-TARS-1.5-7B.mmproj-Q8_0.gguf",
        mmprojUrl = "https://huggingface.co/mradermacher/UI-TARS-1.5-7B-GGUF/resolve/main/UI-TARS-1.5-7B.mmproj-Q8_0.gguf",
        approxSizeLabel = "~5.2 GB"
    )

    val QWEN_25_VL_3B = ModelPreset(
        id = "qwen25_vl_3b",
        displayName = "Qwen2.5-VL-3B (Q4_K_M + Vision Q8)",
        subtitle = "Compact & fast for lower-RAM devices or quicker downloads",
        modelAlias = "qwen2.5-vl-3b",
        modelFileName = "Qwen2.5-VL-3B-Instruct-Q4_K_M.gguf",
        modelUrl = "https://huggingface.co/ggml-org/Qwen2.5-VL-3B-Instruct-GGUF/resolve/main/Qwen2.5-VL-3B-Instruct-Q4_K_M.gguf",
        mmprojFileName = "mmproj-Qwen2.5-VL-3B-Instruct-Q8_0.gguf",
        mmprojUrl = "https://huggingface.co/ggml-org/Qwen2.5-VL-3B-Instruct-GGUF/resolve/main/mmproj-Qwen2.5-VL-3B-Instruct-Q8_0.gguf",
        approxSizeLabel = "~2.5 GB"
    )

    val allPresets: List<ModelPreset> = listOf(
        SICO_GUI_4B_Q4_0,
        SICO_GUI_4B_IQ4_NL,
        SICO_GUI_2B_Q4_K_M,
        SICO_GUI_9B_Q4_0,
        GELAB_ZERO_4B_Q4_0,
        UI_TARS_15_7B_Q4_K_M,
        QWEN_25_VL_3B
    )

    fun byId(id: String): ModelPreset =
        allPresets.firstOrNull { it.id == id } ?: SICO_GUI_4B_Q4_0

    fun recommendForDevice(context: Context): DeviceRecommendation {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val ramGb = ((memInfo.totalMem.toDouble() / (1024.0 * 1024.0 * 1024.0)) + 0.5).toInt()

        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}".trim()
        } else {
            Build.HARDWARE
        }
        val lowerSoc = soc.lowercase()
        val isSnapdragon = lowerSoc.contains("qualcomm") ||
            lowerSoc.contains("qcom") ||
            lowerSoc.contains("sm8") ||
            lowerSoc.contains("snapdragon")

        val recommended = when {
            ramGb >= 10 && isSnapdragon -> SICO_GUI_4B_Q4_0
            ramGb >= 10 -> SICO_GUI_4B_IQ4_NL
            else -> QWEN_25_VL_3B
        }

        val summary = "${Build.MANUFACTURER} ${Build.MODEL} · $soc · ${ramGb}GB RAM"
        return DeviceRecommendation(
            deviceSummary = summary,
            totalRamGb = ramGb,
            isSnapdragon = isSnapdragon,
            recommendedPreset = recommended
        )
    }
}

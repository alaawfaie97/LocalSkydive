package com.localskydive.agent.ui

import android.content.ContentValues
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Build
import android.provider.MediaStore
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.localskydive.agent.R
import com.localskydive.agent.databinding.ActivityMainBinding
import com.localskydive.agent.engine.RunTrace
import com.localskydive.agent.engine.RunVideoRecorder
import java.io.File
import java.util.Locale

/**
 * Run-trace UI helpers extracted from [com.localskydive.agent.MainActivity]:
 * displays the latest trace summary, exports ZIP to Downloads/LocalSkydive, and opens the Share Sheet.
 */
internal object MainActivityTraceHelper {

    fun refreshRunTraceUi(
        activity: AppCompatActivity,
        binding: ActivityMainBinding,
        isBindingReady: () -> Boolean
    ) {
        val appCtx = activity.applicationContext
        Thread {
            val info = try {
                RunTrace.latestRunInfo(appCtx)
            } catch (_: Throwable) {
                null
            }
            activity.runOnUiThread {
                if (!isBindingReady()) return@runOnUiThread
                val armed = RunVideoRecorder.isArmed()
                binding.btnRunVideoToggle.text = activity.getString(
                    if (armed) R.string.run_trace_video_on else R.string.run_trace_video_off
                )
                binding.btnRunVideoToggle.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(activity, if (armed) R.color.accent_green else R.color.bg_input)
                )
                binding.btnRunVideoToggle.setTextColor(
                    ContextCompat.getColor(activity, if (armed) R.color.bg_primary else R.color.text_primary)
                )
                binding.txtRunTraceInfo.text = if (info == null) {
                    activity.getString(R.string.run_trace_none)
                } else {
                    val mb = String.format(Locale.US, "%.1f", info.sizeBytes / (1024.0 * 1024.0))
                    val vid = if (info.hasVideo) {
                        "video " + String.format(Locale.US, "%.1f", info.videoBytes / (1024.0 * 1024.0)) + " MB"
                    } else {
                        "no video"
                    }
                    "Latest run: ${info.runId} · ${info.steps} steps · $mb MB · $vid · filesDir/runs/${info.runId}/"
                }
            }
        }.start()
    }

    fun exportRunTraceZip(
        activity: AppCompatActivity,
        binding: ActivityMainBinding,
        isBindingReady: () -> Boolean,
        onRefresh: () -> Unit
    ) {
        val appCtx = activity.applicationContext
        binding.btnRunTraceExport.isEnabled = false
        binding.btnRunTraceExport.text = activity.getString(R.string.run_trace_export_busy)
        Thread {
            val res = try {
                RunTrace.exportLatestZip(appCtx)
            } catch (_: Throwable) {
                null
            }
            activity.runOnUiThread {
                if (!isBindingReady()) return@runOnUiThread
                binding.btnRunTraceExport.isEnabled = true
                binding.btnRunTraceExport.text = activity.getString(R.string.run_trace_export)
                if (res == null) {
                    Toast.makeText(
                        activity,
                        "No completed run trace to export yet — execute a command first",
                        Toast.LENGTH_LONG
                    ).show()
                    onRefresh()
                    return@runOnUiThread
                }
                val savedName = try {
                    saveTraceZipToDownloads(activity, res.zipFile)
                } catch (_: Throwable) {
                    null
                }
                shareTraceZip(activity, res.zipFile)
                val mb = String.format(Locale.US, "%.2f", res.sizeBytes / (1024.0 * 1024.0))
                Toast.makeText(
                    activity,
                    "📦 Run trace ${res.runId}: ${res.steps} steps · $mb MB" +
                        if (savedName != null) " — saved to $savedName" else "",
                    Toast.LENGTH_LONG
                ).show()
                onRefresh()
            }
        }.start()
    }

    fun saveTraceZipToDownloads(activity: AppCompatActivity, zip: File): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val resolver = activity.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, zip.name)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/LocalSkydive")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            val out = resolver.openOutputStream(uri)
            if (out == null) {
                resolver.delete(uri, null, null)
                return null
            }
            out.use { stream -> zip.inputStream().use { it.copyTo(stream) } }
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            "Downloads/LocalSkydive/${zip.name}"
        } catch (_: Throwable) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Throwable) {
            }
            null
        }
    }

    fun shareTraceZip(activity: AppCompatActivity, zip: File) {
        try {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", zip)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(Intent.createChooser(send, "Share Run Trace (ZIP)"))
        } catch (_: Throwable) {
        }
    }
}

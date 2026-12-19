package com.localskydive.agent.virtualdisplay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.accessibility.SkydiveAccessibilityService
import com.localskydive.agent.safety.SafetyGuard
import com.localskydive.agent.tools.ShizukuBridge
import com.localskydive.agent.tools.ToolExecutionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

data class VirtualDisplayState(
    val isActive: Boolean = false,
    val displayId: Int = -1,
    val statusText: String = "الشاشة الافتراضية متوقفة"
)

/**
 * Background VirtualDisplay controller (inspired by Droidance / zafiro / OpenCyvis).
 * Runs app navigation and taps on an off-screen 720x1560 virtual display via Shizuku
 * so the user can keep using their real phone screen uninterrupted.
 */
object VirtualDisplayController {
    const val WIDTH = 720
    const val HEIGHT = 1560
    private const val DENSITY_DPI = 320

    private val lock = Any()
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var appContextRef: Context? = null
    private var lastFrameBytes: ByteArray? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(VirtualDisplayState())
    val state: StateFlow<VirtualDisplayState> = _state.asStateFlow()

    @Volatile
    var displayId: Int = -1
        private set

    fun isActive(): Boolean = virtualDisplay != null && displayId > 0

    fun statusSummary(): String = _state.value.statusText

    fun start(context: Context): Result<Int> {
        val appCtx = context.applicationContext
        appContextRef = appCtx

        if (!ShizukuBridge.hasPermission()) {
            val msg = "الشاشة الافتراضية تتطلب تفعيل Shizuku ومنح الصلاحية."
            _state.value = VirtualDisplayState(false, -1, msg)
            return Result.failure(IllegalStateException(msg))
        }

        if (isActive()) {
            return Result.success(displayId)
        }

        stop()

        return try {
            val dm = appCtx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val reader = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 2)
            imageReader = reader

            val primaryFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
            val vd = try {
                dm.createVirtualDisplay(
                    "LocalSkydiveVD",
                    WIDTH,
                    HEIGHT,
                    DENSITY_DPI,
                    reader.surface,
                    primaryFlags,
                    null,
                    mainHandler
                )
            } catch (_: SecurityException) {
                dm.createVirtualDisplay(
                    "LocalSkydiveVD",
                    WIDTH,
                    HEIGHT,
                    DENSITY_DPI,
                    reader.surface,
                    0,
                    null,
                    mainHandler
                )
            } ?: throw IllegalStateException("فشل إنشاء VirtualDisplay من نظام DisplayManager")

            virtualDisplay = vd
            val id = vd.display.displayId
            displayId = id
            _state.value = VirtualDisplayState(
                isActive = true,
                displayId = id,
                statusText = "🖥️ الشاشة الافتراضية نشطة (#$id · ${WIDTH}x$HEIGHT)"
            )
            Result.success(id)
        } catch (e: Throwable) {
            stop()
            val msg = "تعذر تشغيل الشاشة الافتراضية: ${e.message}"
            _state.value = VirtualDisplayState(false, -1, msg)
            Result.failure(e)
        }
    }

    fun stop() {
        synchronized(lock) {
            try {
                virtualDisplay?.release()
            } catch (_: Exception) {
            }
            virtualDisplay = null
            try {
                imageReader?.close()
            } catch (_: Exception) {
            }
            imageReader = null
            lastFrameBytes = null
            displayId = -1
        }
        _state.value = VirtualDisplayState(
            isActive = false,
            displayId = -1,
            statusText = "الشاشة الافتراضية متوقفة"
        )
    }

    suspend fun launchApp(context: Context, appOrPackage: String): ToolExecutionResult {
        val id = displayId
        if (!isActive()) {
            return ToolExecutionResult(false, "الشاشة الافتراضية غير نشطة.")
        }
        val comp = resolveLaunchComponent(context, appOrPackage)
            ?: return ToolExecutionResult(false, "لم يتم العثور على التطبيق '$appOrPackage'.")
        val safeComp = "${comp.packageName}/${comp.className}".replace("'", "")
        val cmd = "am start --display $id -n '$safeComp'"
        val out = ShizukuBridge.runSafeShell(cmd)
        val ok = !out.startsWith("Error") && !out.startsWith("Blocked") && !out.contains("Exception", ignoreCase = true)
        return if (ok) {
            delay(550L)
            ToolExecutionResult(true, "Opened ${comp.packageName} on VirtualDisplay #$id", openedExternalScreen = true)
        } else {
            ToolExecutionResult(false, "VirtualDisplay launch failed: $out")
        }
    }

    suspend fun openUri(uri: String, safetyEnabled: Boolean): ToolExecutionResult {
        val id = displayId
        if (!isActive()) return ToolExecutionResult(false, "الشاشة الافتراضية غير نشطة.")
        val clean = uri.trim()
        if (clean.isBlank()) return ToolExecutionResult(false, "Empty URI.")
        if (SafetyGuard.isDangerousTarget(clean, safetyEnabled)) {
            return ToolExecutionResult(false, "Blocked by SafetyGuard: sensitive URI.")
        }
        val escaped = clean.replace("'", "'\\''")
        val out = ShizukuBridge.runSafeShell("am start --display $id -a android.intent.action.VIEW -d '$escaped'")
        val ok = !out.startsWith("Error") && !out.startsWith("Blocked") && !out.contains("Exception", ignoreCase = true)
        return if (ok) {
            delay(550L)
            ToolExecutionResult(true, "Opened URI on VirtualDisplay #$id: $clean", openedExternalScreen = true)
        } else {
            ToolExecutionResult(false, "VirtualDisplay openUri failed: $out")
        }
    }

    suspend fun tap(x: Float, y: Float): Boolean {
        val id = displayId
        if (!isActive()) return false
        val sx = x.toInt().coerceIn(1, WIDTH - 1)
        val sy = y.toInt().coerceIn(1, HEIGHT - 1)
        val out = ShizukuBridge.runSafeShell("input -d $id tap $sx $sy")
        return out.startsWith("exit=0") || out.startsWith("OK")
    }

    suspend fun scroll(
        direction: String,
        distanceFraction: Float = 0.36f,
        durationMs: Long = 380L
    ): Boolean {
        val id = displayId
        if (!isActive()) return false
        val cx = WIDTH / 2
        val half = distanceFraction.coerceIn(0.20f, 0.65f) / 2f
        val (sx, sy, ex, ey) = when (direction.lowercase()) {
            "down" -> listOf(cx, (HEIGHT * (0.52f + half)).toInt(), cx, (HEIGHT * (0.52f - half)).toInt())
            "up" -> listOf(cx, (HEIGHT * (0.48f - half)).toInt(), cx, (HEIGHT * (0.48f + half)).toInt())
            "left" -> listOf((WIDTH * 0.78f).toInt(), HEIGHT / 2, (WIDTH * 0.22f).toInt(), HEIGHT / 2)
            "right" -> listOf((WIDTH * 0.22f).toInt(), HEIGHT / 2, (WIDTH * 0.78f).toInt(), HEIGHT / 2)
            else -> listOf(cx, (HEIGHT * (0.52f + half)).toInt(), cx, (HEIGHT * (0.52f - half)).toInt())
        }
        val dur = durationMs.coerceIn(120L, 1200L)
        val out = ShizukuBridge.runSafeShell("input -d $id swipe $sx $sy $ex $ey $dur")
        return out.startsWith("exit=0") || out.startsWith("OK")
    }

    suspend fun typeText(text: String): Boolean {
        val id = displayId
        if (!isActive()) return false
        val isPureAscii = text.all { it.code in 32..126 }
        if (isPureAscii && text.isNotEmpty()) {
            val encoded = text.replace(" ", "%s").replace("'", "'\\''")
            val out = ShizukuBridge.runSafeShell("input -d $id text '$encoded'")
            if (out.startsWith("exit=0") || out.startsWith("OK")) return true
        }
        // Fallback / Unicode & Arabic path: copy to clipboard then send KEYCODE_PASTE (279)
        val ctx = appContextRef
        if (ctx != null) {
            withContext(Dispatchers.Main) {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("skydive_vd_input", text))
            }
            val pasteOut = ShizukuBridge.runSafeShell("input -d $id keyevent 279")
            return pasteOut.startsWith("exit=0") || pasteOut.startsWith("OK")
        }
        return false
    }

    suspend fun pressBack(): Boolean {
        val id = displayId
        if (!isActive()) return false
        val out = ShizukuBridge.runSafeShell("input -d $id keyevent 4")
        return out.startsWith("exit=0") || out.startsWith("OK")
    }

    suspend fun pressHome(): Boolean {
        val id = displayId
        if (!isActive()) return false
        val out = ShizukuBridge.runSafeShell("input -d $id keyevent 3")
        return out.startsWith("exit=0") || out.startsWith("OK")
    }

    suspend fun captureScreenshotBase64(
        maxWidth: Int = 540,
        jpegQuality: Int = 68,
        somSnapshot: ScreenSnapshot? = null
    ): String? = withContext(Dispatchers.IO) {
        if (!isActive()) return@withContext null
        var bitmap = acquireLatestBitmapFromReader()

        if (bitmap == null) {
            bitmap = captureViaShizukuScreencapFallback(displayId)
        }
        if (bitmap == null) {
            val cached = synchronized(lock) { lastFrameBytes }
            if (cached != null) {
                bitmap = BitmapFactory.decodeByteArray(cached, 0, cached.size)
            }
        }
        val bmp = bitmap ?: return@withContext null

        return@withContext try {
            val scaled = if (bmp.width > maxWidth) {
                val ratio = maxWidth.toFloat() / bmp.width.toFloat()
                val targetH = (bmp.height * ratio).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bmp, maxWidth, targetH, true).also {
                    if (it !== bmp) bmp.recycle()
                }
            } else {
                bmp
            }

            val working = if (somSnapshot != null && somSnapshot.elements.isNotEmpty()) {
                val mutable = if (scaled.isMutable) scaled else {
                    scaled.copy(Bitmap.Config.ARGB_8888, true).also { scaled.recycle() }
                }
                SkydiveAccessibilityService.drawSetOfMarkBadgesOnBitmap(mutable, somSnapshot)
                mutable
            } else {
                scaled
            }

            val out = ByteArrayOutputStream()
            working.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
            working.recycle()
            val bytes = out.toByteArray()
            synchronized(lock) {
                lastFrameBytes = bytes
            }
            Base64.encodeToString(bytes, Base64.NO_WRAP)
        } catch (_: Exception) {
            try { bmp.recycle() } catch (_: Exception) {}
            null
        }
    }

    private fun acquireLatestBitmapFromReader(): Bitmap? {
        val reader = imageReader ?: return null
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return null

        return try {
            val plane = image.planes.firstOrNull() ?: return null
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride.coerceAtLeast(1)
            val rowStride = plane.rowStride
            val rowPadding = (rowStride - pixelStride * WIDTH).coerceAtLeast(0)
            val fullWidth = WIDTH + rowPadding / pixelStride
            val full = Bitmap.createBitmap(fullWidth, HEIGHT, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(buffer)
            if (fullWidth == WIDTH) {
                full
            } else {
                Bitmap.createBitmap(full, 0, 0, WIDTH, HEIGHT).also { full.recycle() }
            }
        } catch (_: Exception) {
            null
        } finally {
            try {
                image.close()
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun captureViaShizukuScreencapFallback(id: Int): Bitmap? {
        val ctx = appContextRef ?: return null
        val cacheDir = ctx.externalCacheDir ?: return null
        val outFile = File(cacheDir, "vd_capture.png")
        val path = outFile.absolutePath.replace("'", "")
        val res = ShizukuBridge.runSafeShell("screencap -d $id -p '$path'")
        if (!res.startsWith("exit=0") && !res.startsWith("OK")) return null
        return if (outFile.exists() && outFile.length() > 100L) {
            BitmapFactory.decodeFile(outFile.absolutePath)
        } else {
            null
        }
    }

    private fun resolveLaunchComponent(context: Context, appOrPackage: String): ComponentName? {
        val q = appOrPackage.trim()
        val pm = context.packageManager
        pm.getLaunchIntentForPackage(q)?.component?.let { return it }

        val lower = q.lowercase()
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        val best = apps.firstOrNull { ri ->
            val lbl = ri.loadLabel(pm).toString().lowercase()
            val pkg = ri.activityInfo.packageName.lowercase()
            lbl == lower || pkg == lower || lbl.contains(lower) || pkg.contains(lower)
        } ?: return null
        return ComponentName(best.activityInfo.packageName, best.activityInfo.name)
    }
}

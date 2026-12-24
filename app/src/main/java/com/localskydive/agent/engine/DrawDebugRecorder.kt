package com.localskydive.agent.engine

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v2.1.2 — تشخيص الرسم المحفوظ لآخر 3 إيماءات رسم:
 *
 * لكل إيماءة رسم (`draw_path` / `draw_paths` / `draw_shape`) نحفظ:
 *  - `filesDir/run_debug/draw_<ts>_before.jpg` — لقطة «قبل» مصغّرة (JPEG · أكبر بُعد ≤ 360px)
 *  - `filesDir/run_debug/draw_<ts>_after.jpg`  — لقطة «بعد» بنفس الدقة
 *  - `filesDir/run_debug/draw_<ts>_stats.txt`  — إحصاء bbox الإيماءة: داخل bbox changed/total + خارج bbox changed/total
 *
 * نُبقي آخر [MAX_KEPT_GESTURES] إيماءات فقط ونحذف ملفات ما قبلها — حتى نرى بعيننا هل ظهر خط على كانفس
 * PENUP/Samsung Notes (لأن «نفّذ 6/6 خط» = نجاح dispatchGesture فقط، لا يعني أن التطبيق رسم).
 *
 * Kotlin نقي (java.io.File فقط) — قابل للاختبار بوحدة JVM.
 */
object DrawDebugRecorder {

    const val DIR_NAME = "run_debug"
    const val MAX_KEPT_GESTURES = 3
    const val MAX_DIM_PX = 360
    const val JPEG_QUALITY = 82
    const val FILE_PREFIX = "draw_"
    const val BEFORE_SUFFIX = "_before.jpg"
    const val AFTER_SUFFIX = "_after.jpg"
    const val STATS_SUFFIX = "_stats.txt"

    private val stampRegex = Regex("""^draw_(\d+)_.*$""")

    /** لقطة مصغّرة محفوظة: أبعاد + ARGB (لإحصاء bbox) + بايتات JPEG (للحفظ). */
    data class Frame(
        val width: Int,
        val height: Int,
        val argb: IntArray,
        val jpeg: ByteArray
    ) {
        fun thumb(): PixelVerifier.Thumb = PixelVerifier.thumbFromArgb(argb, width, height)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Frame) return false
            return width == other.width && height == other.height &&
                argb.contentEquals(other.argb) && jpeg.contentEquals(other.jpeg)
        }

        override fun hashCode(): Int {
            var result = width
            result = 31 * result + height
            result = 31 * result + argb.contentHashCode()
            result = 31 * result + jpeg.contentHashCode()
            return result
        }
    }

    /** إحصاء إيماءة رسم واحدة (يُكتب في `_stats.txt` ويُطبع في اللوج). */
    data class GestureStats(
        val stampMs: Long,
        val packageName: String,
        val actionKind: String,
        val strokesExecuted: Int,
        val attempts: Int,
        /** bbox الإيماءة ببكسل الشاشة + منطقته في إطار التشخيص المحفوظ (360px). */
        val region: PixelVerifier.DrawRegion?,
        /** نتيجة مقارنة «قبل/بعد» داخل bbox + خارجه على إطار التشخيص. */
        val comparison: PixelVerifier.Result?,
        val frameWidth: Int,
        val frameHeight: Int
    ) {
        val confirmed: Boolean get() = PixelVerifier.drawingConfirmed(comparison)

        /** «bbox 220×453px · داخل 64/1056px (6.1%) · خارج 12/14376px (0.1%)». */
        fun bboxText(): String = region?.let { r ->
            "bbox ${r.screenWidthPx}×${r.screenHeightPx}px · " +
                (comparison?.insideOutsideText() ?: "داخل 0/0px · خارج 0/0px")
        } ?: "bbox غير محدد"

        fun statsText(): String {
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(stampMs))
            val cmp = comparison
            return buildString {
                appendLine("stamp_ms=${stampMs}")
                appendLine("time=$time")
                appendLine("package=$packageName")
                appendLine("action=$actionKind")
                appendLine("strokes_executed=$strokesExecuted")
                appendLine("attempts=$attempts")
                appendLine("frame=${frameWidth}x${frameHeight}")
                if (region != null) {
                    appendLine("bbox_screen=${region.screenLeft},${region.screenTop},${region.screenRight},${region.screenBottom}")
                    appendLine("bbox_size_px=${region.screenWidthPx}x${region.screenHeightPx}")
                    appendLine("region_thumb=${region.thumb.left},${region.thumb.top},${region.thumb.right},${region.thumb.bottom}")
                } else {
                    appendLine("bbox_screen=none")
                }
                if (cmp != null) {
                    appendLine("inside_changed=${cmp.changedPixels}")
                    appendLine("inside_total=${cmp.comparedPixels}")
                    appendLine("inside_percent=${cmp.percentText()}")
                    appendLine("outside_changed=${cmp.outsideChangedPixels}")
                    appendLine("outside_total=${cmp.outsideComparedPixels}")
                    appendLine("outside_percent=${cmp.outsidePercentText()}")
                    appendLine("confirmed=${confirmed}")
                } else {
                    appendLine("comparison=none")
                    appendLine("confirmed=false")
                }
            }
        }
    }

    data class Saved(
        val stampMs: Long,
        val beforeFile: String,
        val afterFile: String,
        val statsFile: String,
        val pruned: List<String>
    )

    fun dirFor(filesDir: File): File = File(filesDir, DIR_NAME)

    fun beforeName(stampMs: Long): String = "${FILE_PREFIX}${stampMs}${BEFORE_SUFFIX}"

    fun afterName(stampMs: Long): String = "${FILE_PREFIX}${stampMs}${AFTER_SUFFIX}"

    fun statsName(stampMs: Long): String = "${FILE_PREFIX}${stampMs}${STATS_SUFFIX}"

    /** يستخرج طابع الإيماءة (ms) من اسم ملف `draw_<ts>_*` (null إن لم يطابق). */
    fun stampOf(fileName: String): Long? =
        stampRegex.matchEntire(fileName)?.groupValues?.getOrNull(1)?.toLongOrNull()

    /** أطوار الإيماءات المحفوظة في المجلد (مرتّبة تنازليًا: الأحدث أولًا). */
    fun gestureStamps(dir: File): List<Long> {
        val files = dir.listFiles() ?: return emptyList()
        return files.mapNotNull { stampOf(it.name) }.distinct().sortedDescending()
    }

    /**
     * يحفظ before/after + stats لإيماءة واحدة، ثم يحذف ملفات الإيماءات الأقدم من آخر [keepLatest]
     * (مع إبقاء [keepStamps] دائمًا). يُرجع null عند فشل الكتابة (لا يُفشل الرسم أبدًا).
     */
    fun save(
        dir: File,
        stats: GestureStats,
        before: Frame?,
        after: Frame?,
        keepLatest: Int = MAX_KEPT_GESTURES
    ): Saved? {
        return try {
            if (!dir.exists() && !dir.mkdirs() && !dir.exists()) return null
            val beforeFile = File(dir, beforeName(stats.stampMs))
            val afterFile = File(dir, afterName(stats.stampMs))
            val statsFile = File(dir, statsName(stats.stampMs))
            if (before != null) beforeFile.writeBytes(before.jpeg)
            if (after != null) afterFile.writeBytes(after.jpeg)
            statsFile.writeText(stats.statsText())
            val pruned = pruneOldGestures(dir, keepStamps = setOf(stats.stampMs), keepLatest = keepLatest)
            Saved(
                stampMs = stats.stampMs,
                beforeFile = beforeFile.absolutePath,
                afterFile = afterFile.absolutePath,
                statsFile = statsFile.absolutePath,
                pruned = pruned
            )
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * يحذف ملفات `draw_<ts>_*` لكل الإيماءات الأقدم من آخر [keepLatest] طابعًا (الأحدث أولًا)،
     * مع إبقاء أي طابع في [keepStamps]. يُرجع أسماء الملفات المحذوفة.
     */
    fun pruneOldGestures(
        dir: File,
        keepStamps: Set<Long> = emptySet(),
        keepLatest: Int = MAX_KEPT_GESTURES
    ): List<String> {
        val files = dir.listFiles() ?: return emptyList()
        val stamps = files.mapNotNull { stampOf(it.name) }.distinct().sortedDescending()
        val keep = HashSet<Long>(keepStamps)
        keep.addAll(stamps.take(keepLatest.coerceAtLeast(1)))
        val deleted = ArrayList<String>()
        for (f in files) {
            val stamp = stampOf(f.name) ?: continue
            if (stamp !in keep) {
                try {
                    if (f.delete()) deleted.add(f.name)
                } catch (_: Throwable) {
                }
            }
        }
        return deleted
    }
}

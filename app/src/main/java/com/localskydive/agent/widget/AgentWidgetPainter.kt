package com.localskydive.agent.widget

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.graphics.PathParser
import kotlin.math.ceil
import kotlin.math.sqrt

object AgentWidgetPainter {
    private const val MAX_PIXELS = 1_600_000f

    val measurer = WidgetTextMeasurer { text, size, bold, maxWidth, maxLines ->
        val paint = textPaint(size, bold, 0)
        val natural = ceil(Layout.getDesiredWidth(text, paint)) + 1f
        val layout = textLayout(text, paint, minOf(natural, maxWidth), "start", maxLines)
        val last = layout.lineCount - 1
        val truncated = layout.lineCount > maxLines || (last >= 0 && layout.getEllipsisCount(last) > 0) ||
            (maxLines == 1 && natural > maxWidth + 1.5f)
        TextBox(minOf(natural, maxWidth), layout.height.toFloat(), truncated)
    }

    private fun textPaint(size: Float, bold: Boolean, color: Int) = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textSize = size
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        this.color = color
    }

    private fun textLayout(text: String, paint: TextPaint, width: Float, align: String, maxLines: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, ceil(width).toInt().coerceAtLeast(1))
            .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
            .setAlignment(
                when (align) {
                    "center" -> Layout.Alignment.ALIGN_CENTER
                    "end" -> Layout.Alignment.ALIGN_OPPOSITE
                    else -> Layout.Alignment.ALIGN_NORMAL
                }
            )
            .setIncludePad(false)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()

    fun paint(ops: List<DrawOp>, w: Float, h: Float, density: Float): Bitmap {
        val k = minOf(density, sqrt(MAX_PIXELS / (w * h)))
        val bitmap = Bitmap.createBitmap((w * k).toInt().coerceAtLeast(1), (h * k).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(k, k)
        for (op in ops) draw(canvas, op)
        return bitmap
    }

    private fun fill(colors: List<Int>, x: Float, y: Float, w: Float, h: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        if (colors.size == 1) color = colors[0]
        else shader = LinearGradient(x, y, x + w, y + h, colors.toIntArray(), null, Shader.TileMode.CLAMP)
    }

    private fun draw(c: Canvas, op: DrawOp) {
        when (op) {
            is DrawOp.Box -> c.drawRoundRect(op.x, op.y, op.x + op.w, op.y + op.h, op.radius, op.radius, fill(op.colors, op.x, op.y, op.w, op.h))
            is DrawOp.Text -> {
                val layout = textLayout(op.text, textPaint(op.size, op.bold, op.color), op.w, op.align, op.maxLines)
                c.save()
                c.translate(op.x, op.y)
                layout.draw(c)
                c.restore()
            }
            is DrawOp.Ring -> {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = op.stroke
                    strokeCap = Paint.Cap.ROUND
                    color = op.track
                }
                c.drawCircle(op.cx, op.cy, op.r, p)
                p.color = op.color
                if (op.percent > 0f) c.drawArc(op.cx - op.r, op.cy - op.r, op.cx + op.r, op.cy + op.r, -90f, 3.6f * op.percent, false, p)
            }
            is DrawOp.Oval -> c.drawCircle(op.cx, op.cy, op.r, fill(op.colors, op.cx - op.r, op.cy - op.r, op.r * 2, op.r * 2))
            is DrawOp.Path -> svg(op.d)?.let { path ->
                path.transform(Matrix().apply {
                    setScale(op.w / 100f, op.h / 100f)
                    postTranslate(op.x, op.y)
                })
                c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = op.color
                    if (op.stroke > 0f) {
                        style = Paint.Style.STROKE
                        strokeWidth = op.stroke
                        strokeCap = Paint.Cap.ROUND
                        strokeJoin = Paint.Join.ROUND
                    }
                })
            }
            is DrawOp.Line -> {
                val line = Path()
                op.points.forEachIndexed { i, (x, y) -> if (i == 0) line.moveTo(x, y) else line.lineTo(x, y) }
                val area = Path(line).apply {
                    lineTo(op.points.last().first, op.baseline)
                    lineTo(op.points.first().first, op.baseline)
                    close()
                }
                val top = op.points.minOf { it.second }
                val rgb = op.color and 0xFFFFFF
                c.drawPath(area, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = LinearGradient(0f, top, 0f, op.baseline, rgb or (0x66 shl 24), rgb, Shader.TileMode.CLAMP)
                })
                c.drawPath(line, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = op.stroke
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                    color = op.color
                })
            }
            is DrawOp.Clip -> {
                c.save()
                c.clipPath(Path().apply { addRoundRect(op.x, op.y, op.x + op.w, op.y + op.h, op.radius, op.radius, Path.Direction.CW) })
            }
            DrawOp.Unclip -> c.restore()
            is DrawOp.Countdown, is DrawOp.Button -> Unit
        }
    }

    @SuppressLint("RestrictedApi")
    fun svg(d: String): Path? = try {
        PathParser.createPathFromPathData(d)
    } catch (_: Throwable) {
        null
    }
}

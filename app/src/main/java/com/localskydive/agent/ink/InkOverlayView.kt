package com.localskydive.agent.ink

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Freedive Phase 5 — خط حبر واحد على صفحة الرسم (مبني على `InkLine.kt` من LarryWg/freedive · MIT).
 *
 * يبني مساراً سلساً (Cubic Bézier من [InkStroke.trace]) على مستطيل الصفحة [page] بالبكسل،
 * ويولّد شريط حبر متغيّر العرض (taper + pressure) يُرسم تدريجياً حتى النسبة [paint] (0..1).
 * يُستخدم أيضاً لحساب مسار إيماءة الرسم على كانفس تطبيق خارجي (`line.path` + `gestureDuration`)
 * وللتحقق من أن الضربة تتحرك أبعد من حدود اللمس (`movesPast`) فلا تتحول لنقرة/نقطة.
 */
internal class InkLine(val stroke: InkStroke, page: RectF) {
    // v2.1.5 — spaceUnit: بكسل الوحدة المعيارية 0..100 (لحساب السمك/عدد العينات/المدة كما كانت)؛
    // unit: بكسل وحدة الإحداثيات الفعلية للنمط (100 أو 1000 للدقيق) لتحويل النقاط فقط.
    private val spaceUnit = page.width() / 100f
    private val unit = page.width() / stroke.coordScale.toFloat()
    private val nib = spaceUnit * InkDrawing.nibFactor(stroke.width, stroke.coordScale)
    private val color = InkDrawing.colorAt(stroke.colorIndex)
    private val loop = stroke.closed
    val startX = page.left + stroke.points.first().x * unit
    val startY = page.top + stroke.points.first().y * unit
    val endX = page.left + stroke.points.last().x * unit
    val endY = page.top + stroke.points.last().y * unit
    val path = Path().apply {
        moveTo(startX, startY)
        stroke.trace(stroke.coordScale) { a, b, c, d, x, y ->
            cubicTo(
                page.left + a * unit, page.top + b * unit,
                page.left + c * unit, page.top + d * unit,
                page.left + x * unit, page.top + y * unit
            )
        }
    }
    private val measure = PathMeasure(path, false)
    private val length = measure.length
    private val count = (length / spaceUnit * 2.2f).roundToInt().coerceIn(20, 768)
    private val edges = FloatArray((count + 1) * 4)
    private val pos = FloatArray(2)
    private val tangent = FloatArray(2)
    private val outline = Path()
    private var drawn = -1f
    val duration = (108 + length / spaceUnit * 5.2f + stroke.points.size * 8).toLong().coerceAtMost(1_680)
    val gestureDuration = duration.coerceIn(145, 420)

    // Only sample a ribbon when its turn comes under the pen.
    private fun sampleEdges() {
        for (i in 0..count) {
            val t = i.toFloat() / count
            sample(t)
            val radius = radius(t)
            val dx = -tangent[1] * radius
            val dy = tangent[0] * radius
            edges[i * 4] = pos[0] - dx
            edges[i * 4 + 1] = pos[1] - dy
            edges[i * 4 + 2] = pos[0] + dx
            edges[i * 4 + 3] = pos[1] + dy
        }
    }

    // Never inject a dot or a tight loop that Android may interpret as a tap.
    fun movesPast(slop: Float): Boolean {
        if (length == 0f) return false
        for (ms in 16 until gestureDuration.toInt() step 16) {
            sample(ms.toFloat() / gestureDuration)
            if (hypot(pos[0] - startX, pos[1] - startY) > slop) return true
        }
        return false
    }

    private fun radius(t: Float): Float {
        val taper = if (loop) 1f else {
            val k = minOf(t * 8f, (1f - t) * 5f, 1f)
            0.26f + 0.74f * k * k * (3f - 2f * k)
        }
        val pressure = 0.77f + 0.21f * abs(tangent[1]) + 0.11f * sin(t * 2f * PI.toFloat())
        return nib * pressure * taper
    }

    private fun sample(t: Float) {
        if (!measure.getPosTan(length * t, pos, tangent)) {
            pos[0] = startX
            pos[1] = startY
        }
    }

    fun point(t: Float, out: FloatArray) {
        sample(t)
        out[0] = pos[0]
        out[1] = pos[1]
    }

    fun paint(canvas: Canvas, paint: Paint, t: Float) {
        if (t <= 0f) return
        if (t != drawn) {
            outline.rewind()
            if (length == 0f) {
                outline.addCircle(startX, startY, nib * (0.25f + 0.95f * t), Path.Direction.CW)
            } else {
                if (drawn < 0f) sampleEdges()
                val last = (t * count).toInt()
                sample(t)
                val radius = radius(t)
                val dx = -tangent[1] * radius
                val dy = tangent[0] * radius
                outline.moveTo(edges[0], edges[1])
                for (i in 1..last) outline.lineTo(edges[4 * i], edges[4 * i + 1])
                outline.lineTo(pos[0] - dx, pos[1] - dy)
                outline.quadTo(
                    pos[0] + tangent[0] * radius * 1.5f, pos[1] + tangent[1] * radius * 1.5f,
                    pos[0] + dx, pos[1] + dy
                )
                for (i in last downTo 0) outline.lineTo(edges[4 * i + 2], edges[4 * i + 3])
                outline.quadTo(
                    startX - (edges[3] - edges[1]) * 0.75f,
                    startY + (edges[2] - edges[0]) * 0.75f, edges[0], edges[1]
                )
                outline.close()
            }
            drawn = t
        }
        paint.style = Paint.Style.FILL
        paint.color = color
        canvas.drawPath(outline, paint)
    }
}

/**
 * Freedive Phase 5 — عرض صفحة الرسم العائمة (Pip Ink) مبني على `PipInkView.kt` من LarryWg/freedive (MIT).
 *
 * - يرسم ورقة دافئة داخل إطار البطاقة الداكنة + ضربات الحبر بترتيبها + **سنّ قلم يتحرك بسلاسة** بين
 *   الضربات (قوس رفع خفيف `approach` ثم تتبّع الخط `touch` مع easing).
 * - وضع البث (`streaming=true`): تُضاف الضربات تباعاً كلما وصلت من SSE قبل وصول الرسم النهائي؛
 *   ثم [complete] يتحقق أن كل ما عُرض يطابق الرسم النهائي ويكمل الباقي (وإلا يُرفض فيُعاد العرض).
 * - بعد انتهاء العرض يظهر تلاشي خفيف ويُنادى [play] callback لتمكين زرّي «حفظ» و«إغلاق».
 */
@SuppressLint("ViewConstructor")
class InkOverlayView(
    context: Context,
    drawing: InkDrawing?,
    private val page: RectF,
    private val paper: RectF,
    initialStreaming: Boolean
) : View(context) {

    private val dp = resources.displayMetrics.density
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG)
    private val paperPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            paper.left, paper.top, paper.right, paper.bottom,
            0xFFFFFEFA.toInt(), 0xFFFFF5EB.toInt(), Shader.TileMode.CLAMP
        )
    }
    private val paperEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp
        color = 0x335B4636
    }
    private val nibGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x553B82F6
    }
    private val nibBody = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFFFFFF.toInt()
    }
    private val nibRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * dp
        color = 0xFF1D4ED8.toInt()
    }
    private val nibDot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF2563EB.toInt()
    }

    private val ink = mutableListOf<InkLine>()
    internal val lines: List<InkLine> get() = ink
    private val starts = LongArray(InkStyle.MAX_STROKES_ANY)
    private val tip = FloatArray(2)
    private var index = 0
    private var progress = 0f
    private var lift = 0f
    private var fade = 0f
    private var entrance = 0f
    private var streaming = initialStreaming
    private var completed: (() -> Unit)? = null
    private var played = 0L
    private var playback: ValueAnimator? = null
    // Streamed ink starts as the paper arrives, even for a single dot.
    private val entranceTime = if (initialStreaming) 120L else 170L
    private var endOfInk = if (initialStreaming) 0L else entranceTime
    var detached: (() -> Unit)? = null

    val duration: Long get() = endOfInk + 300L
    val isStreaming: Boolean get() = streaming

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        drawing?.strokes?.forEach(::addLine)
    }

    private fun addLine(stroke: InkStroke) {
        val line = InkLine(stroke, page)
        ink.add(line)
        val i = ink.lastIndex
        if (i > 0) endOfInk += travelTime(i)
        starts[i] = endOfInk
        endOfInk += line.duration
    }

    fun append(stroke: InkStroke): Boolean {
        if (!streaming || ink.size >= InkStyle.MAX_STROKES_ANY) return false
        addLine(stroke)
        advance()
        return true
    }

    // Keep the current pen position only if the validated drawing agrees with every previewed line.
    fun complete(drawing: InkDrawing, finished: () -> Unit): Boolean {
        if (!streaming || ink.size > drawing.strokeCount) return false
        if (ink.indices.any { ink[it].stroke != drawing.strokes[it] }) return false
        for (i in ink.size until drawing.strokeCount) addLine(drawing.strokes[i])
        play(finished)
        return true
    }

    fun play(finished: () -> Unit) {
        streaming = false
        completed = finished
        advance()
    }

    // Drain available lines once. Wait without animating if the model falls behind.
    private fun advance() {
        if (playback != null || ink.isEmpty()) return
        val start = played
        val end = if (streaming) endOfInk else duration
        if (start >= end) return
        val queued = end - start
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            // Speed up long queues while preserving pauses between strokes.
            duration = minOf(queued, (queued + 1_000L) / 2L, 24_000L)
            interpolator = null
            addUpdateListener {
                if (playback !== it) return@addUpdateListener
                seek(start + (it.animatedFraction * queued).toLong())
                if (it.animatedFraction < 1f) return@addUpdateListener
                playback = null
                played = end
                if (played == this@InkOverlayView.duration) {
                    val finished = completed
                    completed = null
                    finished?.invoke()
                } else {
                    advance()
                }
            }
        }
        playback = animator
        animator.start()
    }

    fun cancel() {
        streaming = false
        completed = null
        val previous = playback
        playback = null
        previous?.cancel()
    }

    override fun onDetachedFromWindow() {
        cancel()
        detached?.invoke()
        super.onDetachedFromWindow()
    }

    fun travelTime(i: Int): Long {
        val previous = lines[i - 1]
        val next = lines[i]
        val gap = hypot(next.startX - previous.endX, next.startY - previous.endY)
        return (72f + gap / dp * 0.88f).toLong().coerceAtMost(240L)
    }

    fun seek(time: Long) {
        if (ink.isEmpty()) return
        val i = lines.indices.firstOrNull { time < starts[it] + lines[it].duration } ?: lines.lastIndex
        val line = lines[i]
        entrance = (time.toFloat() / entranceTime).coerceIn(0f, 1f)
        fade = ((time - duration + 300L) / 300f).coerceIn(0f, 1f)
        if (time < starts[i] && i > 0) {
            approach(i, 1f - (starts[i] - time).toFloat() / travelTime(i))
        } else {
            val t = ((time - starts[i]).toFloat() / line.duration).coerceIn(0f, 1f)
            // Ease into and out of each line without pausing at every control point.
            touch(i, t - 0.084f * sin(2f * PI.toFloat() * t))
        }
    }

    fun approach(i: Int, t: Float) {
        if (i <= 0 || i >= lines.size) return
        index = i
        progress = 0f
        lift = sin(t * PI.toFloat())
        val previous = lines[i - 1]
        val next = lines[i]
        val f = t * t * (3f - 2f * t)
        tip[0] = previous.endX + (next.startX - previous.endX) * f
        tip[1] = previous.endY + (next.startY - previous.endY) * f - 10f * dp * lift
        invalidate()
    }

    fun touch(i: Int, t: Float) {
        if (i < 0 || i >= lines.size) return
        index = i
        progress = t
        lift = 0f
        lines[i].point(t, tip)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val scale = 1f - 0.04f * (1f - entrance) * (1f - entrance)
        canvas.save()
        canvas.scale(scale, scale, paper.centerX(), paper.centerY())
        canvas.drawRoundRect(paper, 16f * dp, 16f * dp, paperPaint)
        canvas.drawRoundRect(paper, 16f * dp, 16f * dp, paperEdge)
        if (ink.isNotEmpty()) {
            brush.style = Paint.Style.FILL
            val active = index.coerceIn(0, lines.lastIndex)
            for (i in 0 until active) lines[i].paint(canvas, brush, 1f)
            lines[active].paint(canvas, brush, progress)
            if (fade < 1f) drawNib(canvas)
        }
        canvas.restore()
    }

    private fun drawNib(canvas: Canvas) {
        val alpha = minOf(entrance, 1f - fade).coerceIn(0f, 1f)
        if (alpha <= 0.01f) return
        val size = 0.79f + 0.14f * lift + 0.12f * fade
        val pad = 26f * dp
        val layerNeeded = alpha < 0.99f
        if (layerNeeded) {
            canvas.saveLayerAlpha(
                tip[0] - pad, tip[1] - pad, tip[0] + pad, tip[1] + pad,
                (255 * alpha).roundToInt()
            )
        }
        val x = tip[0]
        val y = tip[1] - 4f * dp * fade
        val r = 6.5f * dp * size
        canvas.drawCircle(x, y, r * 2.05f, nibGlow)
        canvas.drawCircle(x, y, r, nibBody)
        canvas.drawCircle(x, y, r, nibRim)
        canvas.drawCircle(x, y, r * 0.38f, nibDot)
        if (layerNeeded) canvas.restore()
    }
}

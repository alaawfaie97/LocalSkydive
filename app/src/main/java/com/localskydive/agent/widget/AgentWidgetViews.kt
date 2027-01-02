package com.localskydive.agent.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import com.localskydive.agent.MainActivity
import com.localskydive.agent.R
import com.localskydive.agent.ui.WidgetDesignerActivity
import com.localskydive.agent.ui.WidgetInputActivity

object AgentWidgetViews {
    private val LINE_IDS = intArrayOf(
        R.id.txtWidgetLine1, R.id.txtWidgetLine2, R.id.txtWidgetLine3,
        R.id.txtWidgetLine4, R.id.txtWidgetLine5, R.id.txtWidgetLine6
    )
    private val BUTTON_IDS = intArrayOf(R.id.btnWidget1, R.id.btnWidget2, R.id.btnWidget3)
    private val HIT_BOXES = intArrayOf(
        R.id.boxWidgetBtn1, R.id.boxWidgetBtn2, R.id.boxWidgetBtn3, R.id.boxWidgetBtn4, R.id.boxWidgetBtn5, R.id.boxWidgetBtn6,
        R.id.boxWidgetBtn7, R.id.boxWidgetBtn8, R.id.boxWidgetBtn9, R.id.boxWidgetBtn10, R.id.boxWidgetBtn11, R.id.boxWidgetBtn12
    )
    private val HITS = intArrayOf(
        R.id.hitWidgetBtn1, R.id.hitWidgetBtn2, R.id.hitWidgetBtn3, R.id.hitWidgetBtn4, R.id.hitWidgetBtn5, R.id.hitWidgetBtn6,
        R.id.hitWidgetBtn7, R.id.hitWidgetBtn8, R.id.hitWidgetBtn9, R.id.hitWidgetBtn10, R.id.hitWidgetBtn11, R.id.hitWidgetBtn12
    )

    fun build(context: Context, stored: WidgetStored, snapshot: WidgetDataSnapshot, widgetId: Int): RemoteViews = when (stored) {
        is WidgetStored.Spec -> {
            val (w, h) = sizeOf(context, widgetId)
            buildDesign(context, stored.spec, snapshot, widgetId, w, h)
        }
        is WidgetStored.Error -> buildError(context, stored.message)
        WidgetStored.Missing -> buildError(context, WidgetStoreCodec.MSG_UNSET)
    }

    private fun sizeOf(context: Context, widgetId: Int): Pair<Float, Float> {
        val o = AppWidgetManager.getInstance(context).getAppWidgetOptions(widgetId)
        val portrait = context.resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val w = o?.getInt(if (portrait) AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH else AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH) ?: 0
        val h = o?.getInt(if (portrait) AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT else AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT) ?: 0
        return if (w < 30 || h < 30) 330f to 170f else w.toFloat() to h.toFloat()
    }

    fun buildDesign(
        context: Context,
        spec: AgentWidgetSpec,
        snapshot: WidgetDataSnapshot,
        widgetId: Int,
        w: Float,
        h: Float,
        interactive: Boolean = true
    ): RemoteViews {
        val resolved = AgentWidgetResolver.resolve(spec, snapshot)
        val density = context.resources.displayMetrics.density
        val tree = WidgetDesigns.pick(spec, resolved, snapshot, w, h)
        val ops = WidgetCanvasLayout.layout(tree, w, h, WidgetPalette.of(spec.style), AgentWidgetPainter.measurer).ops

        val rv = RemoteViews(context.packageName, R.layout.widget_agent_canvas)
        rv.setImageViewBitmap(R.id.imgWidgetCanvas, AgentWidgetPainter.paint(ops, w, h, density))
        rv.setContentDescription(
            R.id.widgetCanvasRoot,
            ops.filterIsInstance<DrawOp.Text>().joinToString(", ") { it.text }.ifEmpty { resolved.title }
        )
        fun inset(id: Int, x: Float, y: Float, cw: Float, ch: Float) {
            rv.setViewVisibility(id, View.VISIBLE)
            rv.setViewPadding(
                id, (x * density).toInt(), (y * density).toInt(),
                ((w - x - cw) * density).toInt().coerceAtLeast(0), ((h - y - ch) * density).toInt().coerceAtLeast(0)
            )
        }

        val clock = ops.filterIsInstance<DrawOp.Countdown>().firstOrNull()
        val event = resolved.event
        if (clock != null && event != null) {
            inset(R.id.boxWidgetClock, clock.x, clock.y, clock.w, clock.h)
            rv.setTextColor(R.id.chronoWidgetCanvas, clock.color)
            rv.setTextViewTextSize(R.id.chronoWidgetCanvas, TypedValue.COMPLEX_UNIT_PX, clock.size * density)
            rv.setChronometerCountDown(R.id.chronoWidgetCanvas, true)
            val base = SystemClock.elapsedRealtime() + (event.atMs - System.currentTimeMillis())
            rv.setChronometer(R.id.chronoWidgetCanvas, base, null, true)
        } else {
            rv.setViewVisibility(R.id.boxWidgetClock, View.GONE)
            rv.setChronometer(R.id.chronoWidgetCanvas, SystemClock.elapsedRealtime(), null, false)
        }

        val taps = if (interactive) ops.filterIsInstance<DrawOp.Button>() else emptyList()
        for (i in HIT_BOXES.indices) {
            val op = taps.getOrNull(i)
            val button = op?.let { spec.buttons.getOrNull(it.index) }
            if (op == null || button == null) {
                rv.setViewVisibility(HIT_BOXES[i], View.GONE)
                continue
            }
            inset(HIT_BOXES[i], op.x, op.y, op.w, op.h)
            rv.setContentDescription(HITS[i], button.label)
            rv.setOnClickPendingIntent(HITS[i], tapIntent(context, widgetId, op.index, button))
        }

        rv.setViewVisibility(R.id.txtWidgetBadge, if (snapshot.webStale) View.VISIBLE else View.GONE)
        rv.setTextViewText(R.id.txtWidgetBadge, resolved.updatedLabel)
        if (interactive) {
            val rootIntent = if (spec.fields.isNotEmpty() && spec.data.isEmpty()) {
                editPendingIntent(context, widgetId, "", ((widgetId and 0xFFFF) * 100) + 39)
            } else {
                refreshPendingIntent(context, widgetId)
            }
            rv.setOnClickPendingIntent(R.id.widgetCanvasRoot, rootIntent)
        }
        return rv
    }

    fun buildError(context: Context, message: String, interactive: Boolean = true): RemoteViews {
        val pkg = context.packageName
        val rv = RemoteViews(pkg, R.layout.widget_agent)
        rv.setTextViewText(R.id.txtWidgetTitle, "🧩 LocalSkydive")
        rv.setTextViewText(R.id.txtWidgetError, message.ifBlank { WidgetStoreCodec.MSG_DEFAULT_INVALID })
        rv.setViewVisibility(R.id.txtWidgetError, View.VISIBLE)
        rv.setViewVisibility(R.id.txtWidgetBigNumber, View.GONE)
        rv.setViewVisibility(R.id.widgetProgress, View.GONE)
        for (id in LINE_IDS) rv.setViewVisibility(id, View.GONE)
        for (id in BUTTON_IDS) rv.setViewVisibility(id, View.GONE)
        rv.setContentDescription(R.id.widgetRoot, "LocalSkydive widget — ${message.ifBlank { WidgetStoreCodec.MSG_DEFAULT_INVALID }}")
        if (interactive) rv.setOnClickPendingIntent(R.id.widgetRoot, designerPendingIntent(context))
        return rv
    }

    private fun tapIntent(context: Context, widgetId: Int, index: Int, button: WidgetButton): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val code = ((widgetId and 0xFFFF) * 100) + 40 + index
        fun activity(intent: Intent) =
            PendingIntent.getActivity(context, code, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)
        return when (button.action) {
            // Opens the app with the command typed in; the user reviews it and taps Run.
            WidgetButton.COMMAND -> activity(
                Intent(context, MainActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, button.target)
            )
            WidgetButton.REFRESH -> refreshPendingIntent(context, widgetId)
            WidgetButton.OPEN_URL -> activity(Intent(Intent.ACTION_VIEW, Uri.parse(button.target)))
            WidgetButton.OPEN_APP -> context.packageManager.getLaunchIntentForPackage(button.target)?.let { activity(it) }
                ?: refreshPendingIntent(context, widgetId)
            WidgetButton.EDIT -> editPendingIntent(context, widgetId, button.target, code)
            else -> PendingIntent.getBroadcast(
                context,
                code,
                Intent(context, AgentWidgetButtonReceiver::class.java)
                    .setAction(AgentWidgetProvider.ACTION_TAP)
                    .setData(Uri.parse("skydive://agent-widget/$widgetId/tap/$index"))
                    .putExtra(AgentWidgetProvider.EXTRA_INDEX, index)
                    .putExtra(AgentWidgetProvider.EXTRA_WIDGET_ID, widgetId)
                    .putExtra(AgentWidgetProvider.EXTRA_BUTTON_LABEL, button.label),
                flags
            )
        }
    }

    private fun editPendingIntent(context: Context, widgetId: Int, fieldId: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, WidgetInputActivity::class.java).apply {
            data = Uri.parse("skydive://agent-widget/$widgetId/edit/$fieldId")
            putExtra(WidgetInputActivity.EXTRA_WIDGET_ID, widgetId)
            putExtra(WidgetInputActivity.EXTRA_FIELD_ID, fieldId)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun refreshPendingIntent(context: Context, widgetId: Int): PendingIntent = PendingIntent.getBroadcast(
        context,
        9803,
        Intent(context, AgentWidgetButtonReceiver::class.java).setAction(AgentWidgetProvider.ACTION_REFRESH)
            .setData(Uri.parse("skydive://agent-widget/$widgetId/refresh"))
            .putExtra(AgentWidgetProvider.EXTRA_WIDGET_ID, widgetId),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun designerPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, WidgetDesignerActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            context,
            9801,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}

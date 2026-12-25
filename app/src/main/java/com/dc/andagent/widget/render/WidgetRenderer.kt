package com.dc.andagent.widget.render

import android.appwidget.AppWidgetManager
import android.app.PendingIntent
import android.view.View
import android.os.Build
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.util.TypedValue
import android.widget.RemoteViews
import java.io.InputStream
import com.dc.andagent.R
import com.dc.andagent.widget.data.DataCache
import com.dc.andagent.widget.data.DeviceState
import com.dc.andagent.widget.model.*
import com.dc.andagent.MainActivity
import com.dc.andagent.widget.widget.ChatWidgetProvider
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter

object WidgetRenderer {
    fun snapshot(
        context: Context,
        spec: WidgetSpec? = null,
        recordId: String? = null,
        includeSamples: Boolean = false
    ): DataSnapshot {
        val cached = if (spec != null && recordId != null) DataCache(context).snapshot(recordId) else emptyMap()
        val sources = if (includeSamples && spec != null) {
            val merged = cached.toMutableMap()
            spec.data?.sources?.forEach { (key, source) ->
                if (merged[key].isNullOrEmpty() && source.sample.isNotEmpty()) merged[key] = source.sample
            }
            merged
        } else cached
        return DataSnapshot(LocalDate.now(), DeviceState.batteryPercent(context), sources)
    }

    fun forHost(context: Context, spec: WidgetSpec, recordId: String?, widgetId: Int): RemoteViews {
        val sizes = WidgetSizing.sizes(AppWidgetManager.getInstance(context).getAppWidgetOptions(widgetId))
        val views = sizes.associateWith { render(context, spec, recordId, widgetId, it.width, it.height) }
        return if (views.size == 1 || Build.VERSION.SDK_INT < 31) views.values.first() else RemoteViews(views)
    }

    fun render(
        context: Context,
        requested: WidgetSpec,
        recordId: String?,
        widgetId: Int = 0,
        width: Float = 320f,
        height: Float = 200f,
        preview: Boolean = false
    ): RemoteViews {
        SpecCodec.validate(requested)
        val data = snapshot(context, requested, recordId, includeSamples = preview)
        val fitted = WidgetSizing.fit(context, requested, width, height, data)
        val spec = fitted.spec
        val strings = context
        return RemoteViews(context.packageName, R.layout.widget_root).apply {
            if (Build.VERSION.SDK_INT >= 31) {
                setColorStateList(R.id.widget_background, "setBackgroundTintList", ColorStateList.valueOf(Color.parseColor(spec.background)))
            } else {
                setInt(R.id.widget_background, "setBackgroundColor", Color.parseColor(spec.background))
            }
            val p = dp(context, spec.padding)
            setViewPadding(R.id.widget_background, p, p, p, p)
            removeAllViews(R.id.widget_content)
            addView(R.id.widget_content, node(context, spec.root, data, (width - spec.padding * 2).coerceAtLeast(1f), if (preview) 0 else widgetId, preview, strings))
            setViewVisibility(R.id.widget_footer, if (fitted.footer) View.VISIBLE else View.GONE)
            setTextViewText(R.id.widget_status, "更新 " + LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")))
            // Node-level clicks take precedence; the whole card only opens the editor when nothing else is clickable.
            if (recordId != null && !hasClick(spec.root)) {
                val edit = Intent(context, MainActivity::class.java).apply {
                    this.data = Uri.parse("andagent://edit/$recordId/$widgetId")
                    putExtra("recordId", recordId)
                }
                setOnClickPendingIntent(R.id.widget_content, PendingIntent.getActivity(context, widgetId, edit, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            }
            if (widgetId > 0) {
                val refresh = Intent(context, ChatWidgetProvider::class.java).apply {
                    action = ChatWidgetProvider.REFRESH
                    this.data = Uri.parse("andagent://refresh/$widgetId")
                    putExtra("widgetId", widgetId)
                }
                setOnClickPendingIntent(R.id.widget_refresh, PendingIntent.getBroadcast(context, widgetId, refresh, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            }
        }
    }

    /** True when any node declares its own click target. */
    private fun hasClick(n: WidgetNode): Boolean = n.click != null || n.children.any(::hasClick)

    private fun clickPending(context: Context, click: String, widgetId: Int): PendingIntent {
        val uri = Uri.parse(click)
        val intent = if (uri.scheme.equals("andagent", ignoreCase = true)) {
            Intent(context, MainActivity::class.java).setData(uri)
        } else {
            Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        // Same widget + same URI share one PendingIntent so layout variants never overwrite each other.
        val request = (widgetId * 31 + click.hashCode()) and 0x7FFFFFFF
        return PendingIntent.getActivity(context, request, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun node(context: Context, n: WidgetNode, data: DataSnapshot, width: Float, widgetId: Int, preview: Boolean, strings: Context): RemoteViews {
        val layout = when(n.type) {
            NodeType.COLUMN -> R.layout.node_column
            NodeType.ROW -> R.layout.node_row
            NodeType.TEXT -> R.layout.node_text
            NodeType.SPACER -> R.layout.node_spacer
            NodeType.PROGRESS -> R.layout.node_progress
            NodeType.IMAGE -> R.layout.node_image
            NodeType.GAUGE -> R.layout.node_gauge
            NodeType.CHART -> R.layout.node_chart
        }
        val widthPx = dp(context, width).coerceAtLeast(1)
        val heightPx = dp(context, WidgetNodeRules.effectiveHeight(n.type, n.height).toFloat()).coerceAtLeast(1)
        return RemoteViews(context.packageName, layout).apply {
            val p = dp(context, n.padding)
            setViewPadding(R.id.node, p, p, p, p)
            if (!preview) n.click?.let { setOnClickPendingIntent(R.id.node, clickPending(context, it, widgetId)) }
            when(n.type) {
                NodeType.COLUMN, NodeType.ROW -> {
                    removeAllViews(R.id.node)
                    val inner = (width - n.padding * 2).coerceAtLeast(1f)
                    val fixed = n.children.filter { it.type == NodeType.SPACER }.sumOf { it.size }
                    val share = ((inner - fixed) / maxOf(1, n.children.count { it.type != NodeType.SPACER })).coerceAtLeast(1f)
                    n.children.forEach {
                        val childWidth = if (n.type == NodeType.ROW) { if (it.type == NodeType.SPACER) it.size.toFloat() else share } else inner
                        val child = node(context, it, data, childWidth, widgetId, preview, strings)
                        if (Build.VERSION.SDK_INT >= 31 && n.type == NodeType.ROW && it.type != NodeType.SPACER) child.setViewLayoutWidth(R.id.node, childWidth, TypedValue.COMPLEX_UNIT_DIP)
                        addView(R.id.node, child)
                    }
                }
                NodeType.TEXT -> {
                    val value = Bindings.text(n, data)
                    setInt(R.id.node, "setMaxLines", n.maxLines)
                    setTextViewText(R.id.node, value)
                    setContentDescription(R.id.node, value)
                    setTextViewTextSize(R.id.node, TypedValue.COMPLEX_UNIT_SP, n.textSize.toFloat())
                    setTextColor(R.id.node, Color.parseColor(n.color))
                }
                NodeType.SPACER -> {
                    if (Build.VERSION.SDK_INT >= 31) {
                        setViewLayoutHeight(R.id.node, n.size.toFloat(), TypedValue.COMPLEX_UNIT_DIP)
                        setViewLayoutWidth(R.id.node, n.size.toFloat(), TypedValue.COMPLEX_UNIT_DIP)
                    }
                }
                NodeType.PROGRESS -> {
                    setProgressBar(R.id.node, 100, Bindings.progress(n, data), false)
                    setContentDescription(
                        R.id.node,
                        if (n.binding == Binding.BATTERY && data.battery == null) "电量未知"
                        else "${Bindings.progress(n, data)}%"
                    )
                }
                NodeType.IMAGE -> {
                    runCatching {
                        val uriString = if (n.binding == Binding.DATA) data.value(n.source, n.field) ?: n.fallback else n.image
                        val bitmap = if (WidgetNodeRules.imageUriAllowed(uriString)) {
                            imageBitmap(context, uriString!!, widthPx, heightPx)
                        } else null
                        if (bitmap == null) {
                            setViewVisibility(R.id.node, View.GONE)
                        } else {
                            setImageViewBitmap(R.id.node, bitmap)
                            setContentDescription(R.id.node, n.text.ifBlank { "图片" })
                        }
                    }.onFailure { setViewVisibility(R.id.node, View.GONE) }
                }
                NodeType.GAUGE -> {
                    val value = Bindings.progress(n, data)
                    val side = minOf(heightPx, widthPx).coerceAtLeast(1)
                    val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bitmap)
                    val color = Color.parseColor(n.color)
                    val bounds = RectF(side * 0.12f, side * 0.12f, side * 0.88f, side * 0.88f)
                    val stroke = side * 0.10f
                    val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = stroke
                        strokeCap = Paint.Cap.ROUND
                        this.color = Color.argb(0x40, Color.red(color), Color.green(color), Color.blue(color))
                    }
                    canvas.drawArc(bounds, WidgetNodeRules.GAUGE_START_DEGREES, WidgetNodeRules.GAUGE_MAX_SWEEP, false, track)
                    val sweep = WidgetNodeRules.gaugeSweep(value)
                    if (sweep > 0f) {
                        val progress = Paint(track).apply { this.color = color }
                        canvas.drawArc(bounds, WidgetNodeRules.GAUGE_START_DEGREES, sweep, false, progress)
                    }
                    setImageViewBitmap(R.id.node, bitmap)
                    setContentDescription(R.id.node, "$value%")
                }
                NodeType.CHART -> {
                    val raw = if (n.binding == Binding.DATA) data.value(n.source, n.field) ?: n.fallback else null
                    val series = WidgetNodeRules.parseSeries(raw)
                    val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
                    val density = context.resources.displayMetrics.density
                    val inset = 2f * density
                    val points = WidgetNodeRules.polyline(series, widthPx.toFloat(), heightPx.toFloat(), inset)
                    val strokeWidth = maxOf(2f, 1.5f * density)
                    val color = Color.parseColor(n.color)
                    val canvas = Canvas(bitmap)
                    if (points.size == 1) {
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            style = Paint.Style.FILL
                            this.color = color
                        }
                        val (x, y) = points[0]
                        canvas.drawCircle(x, y, strokeWidth, paint)
                    } else if (points.size > 1) {
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            style = Paint.Style.STROKE
                            this.strokeWidth = strokeWidth
                            strokeJoin = Paint.Join.ROUND
                            strokeCap = Paint.Cap.ROUND
                            this.color = color
                        }
                        val path = Path()
                        path.moveTo(points[0].first, points[0].second)
                        for (i in 1 until points.size) path.lineTo(points[i].first, points[i].second)
                        canvas.drawPath(path, paint)
                    }
                    setImageViewBitmap(R.id.node, bitmap)
                    val last = series.lastOrNull()
                    val label = when {
                        last == null -> "暂无数据"
                        last == last.toLong().toDouble() -> last.toLong().toString()
                        else -> last.toString()
                    }
                    setContentDescription(R.id.node, label)
                }
            }
        }
    }

    /** Upper bound of the encoded image snapshot read for one IMAGE node. */
    private const val MAX_IMAGE_BYTES = 4 * 1024 * 1024

    /**
     * Both decode passes read the same bounded byte snapshot: reopening a content URI could hand back
     * different content each time, which would let the inSampleSize budget computed on a small first
     * pass be bypassed by a huge second pass.
     */
    private fun imageBitmap(context: Context, uriString: String, widthPx: Int, heightPx: Int): Bitmap? {
        return try {
            val uri = Uri.parse(uriString)
            val opened = context.contentResolver.openInputStream(uri) ?: resourceStream(context, uri)
            val bytes = opened?.use { readBounded(it) } ?: return null
            if (bytes.isEmpty()) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            // With inJustDecodeBounds the decode call returns null by contract; success is outWidth > 0.
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return null
            val sample = WidgetNodeRules.decodeSampleSize(srcW, srcH, widthPx, heightPx)
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
            try {
                val decodedW = src.width
                val decodedH = src.height
                if (decodedW <= 0 || decodedH <= 0) return null
                val scale = maxOf(widthPx.toFloat() / decodedW, heightPx.toFloat() / decodedH)
                val dstW = decodedW * scale
                val dstH = decodedH * scale
                val left = (widthPx - dstW) / 2f
                val top = (heightPx - dstH) / 2f
                val out = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                Canvas(out).drawBitmap(src, null, RectF(left, top, left + dstW, top + dstH), paint)
                return out
            } finally {
                if (!src.isRecycled) src.recycle()
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** Returns null when the stream is longer than [MAX_IMAGE_BYTES] so oversized images are dropped, not buffered. */
    private fun readBounded(stream: InputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            if (out.size() + read > MAX_IMAGE_BYTES) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun resourceStream(context: Context, uri: Uri): InputStream? {
        if (!uri.scheme.equals("android.resource", ignoreCase = true)) return null
        val segments = uri.pathSegments
        if (segments.size < 2) return null
        val id = context.resources.getIdentifier(segments[1].substringBeforeLast('.'), segments[0], uri.authority)
        return if (id != 0) context.resources.openRawResource(id) else null
    }

    private fun dp(context: Context, v: Int) = (context.resources.displayMetrics.density * v).toInt()
    private fun dp(context: Context, v: Float) = (context.resources.displayMetrics.density * v).toInt()
}

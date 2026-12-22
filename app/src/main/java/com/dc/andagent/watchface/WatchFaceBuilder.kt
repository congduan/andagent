package com.dc.andagent.watchface

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.UUID
import kotlin.math.cos
import kotlin.math.sin

/**
 * Procedurally draws an OPPO Watch S "enginewf script" watch face (466/468 px round canvas):
 * background, digits, date tiles, icons -> PNG atlas; scene JSON; main.js; packs the .bin.
 * Everything is drawn with Canvas/Paint, no bundled artwork.
 */
object WatchFaceBuilder {
    private const val W = 468
    private const val H = 468

    private const val BIG_W = 62; private const val BIG_H = 110
    private const val SMALL_W = 20; private const val SMALL_H = 30
    private const val TILE_W = 36; private const val TILE_H = 32
    private const val WEEK_W = 60; private const val WEEK_H = 32
    private const val BAT_W = 46; private const val BAT_H = 32

    private const val X_H_HI = 99
    private const val X_H_LO = 161
    private const val X_COLON = 223
    private const val X_M_HI = 245
    private const val X_M_LO = 307
    private const val Y_TIME = 150
    private const val X_WEEK = 154
    private const val X_MONTH = 236
    private const val X_SLASH = 274
    private const val X_DAY = 290
    private const val Y_DATE = 106
    private const val X_STEP_ICON = 92
    private const val X_STEPS = 124
    private const val Y_BOTTOM = 334
    private const val X_BAT_ICON = 286
    private const val X_BATTERY = 322

    private val WEEKDAYS = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")

    class Built(
        val bin: ByteArray,
        val previewPng: ByteArray,
        val aodPng: ByteArray,
        val info: EngineWf.Info,
        val packageName: String,
        val uuid: String,
        val name: String,
    )

    private class Sprites(
        val pngs: List<ByteArray>,
        val ids: Map<String, Any>, // Int or List<Int>
        val bitmaps: Map<String, Any>, // Bitmap or List<Bitmap>
    )

    private fun parseColor(hex: String, fallback: Int): Int {
        return try {
            Color.parseColor(if (hex.startsWith("#")) hex else "#$hex")
        } catch (e: Exception) {
            fallback
        }
    }

    private fun textPaint(size: Float, bold: Boolean, color: Int, cjk: Boolean = false): Paint {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.textSize = size
        p.color = color
        p.typeface = if (cjk) Typeface.create("sans-serif", Typeface.NORMAL)
        else Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
        return p
    }

    private fun centerText(c: Canvas, text: String, left: Float, top: Float, w: Float, h: Float, paint: Paint) {
        val fm = paint.fontMetrics
        val tw = paint.measureText(text)
        val th = fm.descent - fm.ascent
        val x = left + (w - tw) / 2f
        val y = top + (h - th) / 2f - fm.ascent
        c.drawText(text, x, y, paint)
    }

    private fun blank(w: Int, h: Int): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)

    private fun png(bmp: Bitmap): ByteArray {
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        return bos.toByteArray()
    }

    private fun bgBitmap(accent: Int, bg: Int, dim: Boolean): Bitmap {
        val bmp = blank(W, H)
        val c = Canvas(bmp)
        if (dim) {
            c.drawColor(Color.BLACK)
            val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = 1f; color = Color.rgb(70, 62, 40)
            }
            c.drawCircle(234f, 234f, 220f, ring)
            return bmp
        }
        val top = bg
        val bottom = Color.rgb(
            (Color.red(bg) * 0.92f).toInt().coerceAtLeast(0),
            (Color.green(bg) * 0.92f).toInt().coerceAtLeast(0),
            (Color.blue(bg) * 0.92f).toInt().coerceAtLeast(0),
        )
        val lp = Paint().apply { shader = LinearGradient(0f, 0f, 0f, H.toFloat(), top, bottom, Shader.TileMode.CLAMP) }
        c.drawRect(0f, 0f, W.toFloat(), H.toFloat(), lp)
        // soft halo behind the time
        val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val haloColor = Color.argb(30, Color.red(accent), Color.green(accent), Color.blue(accent))
        val haloTransparent = Color.argb(0, Color.red(accent), Color.green(accent), Color.blue(accent))
        haloPaint.shader = RadialGradient(234f, 205f, 200f, haloColor, haloTransparent, Shader.TileMode.CLAMP)
        c.drawCircle(234f, 205f, 200f, haloPaint)
        // rings
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 1f
            color = Color.argb(90, Color.red(accent), Color.green(accent), Color.blue(accent))
        }
        c.drawCircle(234f, 234f, 219f, ring)
        val ring2 = Paint(ring).apply {
            color = Color.argb(28, Color.red(accent), Color.green(accent), Color.blue(accent))
        }
        c.drawCircle(234f, 234f, 211f, ring2)
        // 12 hour ticks
        for (i in 0 until 12) {
            val a = Math.toRadians((i * 30).toDouble())
            val r0 = 208f; val r1 = if (i % 3 == 0) 214f else 211f
            val x0 = 234f + (r0 * sin(a)).toFloat()
            val y0 = 234f - (r0 * cos(a)).toFloat()
            val x1 = 234f + (r1 * sin(a)).toFloat()
            val y1 = 234f - (r1 * cos(a)).toFloat()
            val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                strokeWidth = if (i % 3 == 0) 2.4f else 1.2f
                color = Color.argb(if (i % 3 == 0) 110 else 60, Color.red(accent), Color.green(accent), Color.blue(accent))
            }
            c.drawLine(x0, y0, x1, y1, tp)
        }
        val div = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeWidth = 1f
            color = Color.argb(40, Color.red(accent), Color.green(accent), Color.blue(accent))
        }
        c.drawLine(150f, 316f, 318f, 316f, div)
        return bmp
    }

    private fun digitBitmaps(count: Int, w: Int, h: Int, textSize: Float, color: Int): List<Bitmap> {
        val p = textPaint(textSize, true, color)
        return (0 until count).map { d ->
            val b = blank(w, h)
            centerText(Canvas(b), d.toString(), 0f, 0f, w.toFloat(), h.toFloat(), p)
            b
        }
    }

    private fun labelBitmaps(labels: List<String>, w: Int, h: Int, textSize: Float, color: Int, cjk: Boolean = false): List<Bitmap> {
        val p = textPaint(textSize, true, color, cjk)
        return labels.map { s ->
            val b = blank(w, h)
            centerText(Canvas(b), s, 0f, 0f, w.toFloat(), h.toFloat(), p)
            b
        }
    }

    private fun iconSteps(color: Int): Bitmap {
        val b = blank(28, 28)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }
        val s = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color; style = Paint.Style.STROKE; strokeWidth = 2.8f; strokeCap = Paint.Cap.ROUND
        }
        c.drawCircle(19f, 6f, 3.2f, p)
        c.drawLine(17f, 11f, 13f, 19f, s)
        c.drawLine(13f, 19f, 7f, 26f, s)
        c.drawLine(13f, 19f, 21f, 26f, s)
        val thin = Paint(s).apply { strokeWidth = 2f }
        c.drawLine(16f, 12f, 9f, 16f, thin)
        c.drawLine(16f, 12f, 23f, 16f, thin)
        return b
    }

    private fun iconBattery(color: Int): Bitmap {
        val b = blank(28, 28)
        val c = Canvas(b)
        val o = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 2f; this.color = color
        }
        c.drawRoundRect(RectF(3f, 8f, 22f, 20f), 3f, 3f, o)
        val f = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; this.color = color }
        c.drawRect(24f, 11f, 26f, 17f, f)
        c.drawRect(6f, 11f, 12f, 17f, f)
        return b
    }

    private fun colonBitmap(color: Int): Bitmap {
        val b = blank(22, BIG_H)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }
        c.drawCircle(11f, 38f, 4f, p)
        c.drawCircle(11f, 72f, 4f, p)
        return b
    }

    private fun slashBitmap(color: Int): Bitmap {
        val b = blank(14, 32)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; strokeWidth = 2f; style = Paint.Style.STROKE }
        c.drawLine(3f, 26f, 11f, 6f, p)
        return b
    }

    private fun minusBitmap(color: Int): Bitmap {
        val b = blank(SMALL_W, SMALL_H)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }
        c.drawRect(5f, 14f, 15f, 17f, p)
        return b
    }

    private fun buildSprites(accent: Int, bg: Int, dim: Boolean): Sprites {
        val pngs = ArrayList<ByteArray>()
        val ids = LinkedHashMap<String, Any>()
        val bmps = LinkedHashMap<String, Any>()

        fun addSingle(key: String, bmp: Bitmap) {
            ids[key] = pngs.size
            pngs.add(png(bmp))
            bmps[key] = bmp
        }

        fun addList(key: String, list: List<Bitmap>) {
            val start = pngs.size
            for (b in list) pngs.add(png(b))
            ids[key] = (start until start + list.size).toList()
            bmps[key] = list
        }

        val timeColor: Int
        val subColor: Int
        if (dim) {
            timeColor = Color.rgb(208, 160, 84)
            subColor = Color.rgb(150, 124, 72)
        } else {
            timeColor = Color.rgb(248, 250, 252)
            subColor = accent
        }

        addSingle("bg", bgBitmap(accent, bg, dim))
        addList("big", digitBitmaps(10, BIG_W, BIG_H, 96f, timeColor))
        addSingle("colon", colonBitmap(timeColor))
        addSingle("slash", slashBitmap(subColor))
        addList("week", labelBitmaps(WEEKDAYS.toList(), WEEK_W, WEEK_H, 20f, subColor, cjk = true))
        addList("month", labelBitmaps((1..12).map { String.format(Locale.US, "%02d", it) }, TILE_W, TILE_H, 20f, subColor))
        addList("day", labelBitmaps((1..31).map { String.format(Locale.US, "%02d", it) }, TILE_W, TILE_H, 20f, subColor))
        if (!dim) {
            addList("small", digitBitmaps(10, SMALL_W, SMALL_H, 22f, timeColor))
            addSingle("minus", minusBitmap(subColor))
            addSingle("icon_steps", iconSteps(accent))
            addSingle("icon_battery", iconBattery(accent))
            addList("battery", labelBitmaps((0..100).map { it.toString() }, BAT_W, BAT_H, 20f, subColor))
        }
        return Sprites(pngs, ids, bmps)
    }

    @Suppress("UNCHECKED_CAST")
    private fun buildScene(sceneName: String, sp: Sprites, dim: Boolean): JSONObject {
        fun idOf(key: String): Int = sp.ids[key] as Int
        fun idsOf(key: String): List<Int> = sp.ids[key] as List<Int>
        fun item(type: String, key: String? = null, ids: List<Int>, x: Int, y: Int, extra: (JSONObject) -> Unit = {}): JSONObject {
            val o = JSONObject()
            o.put("type", type)
            if (key != null) o.put("key", key)
            o.put("ids", JSONArray(ids))
            o.put("x", x)
            o.put("y", y)
            extra(o)
            return o
        }
        val arr = JSONArray()
        arr.put(item("static", null, listOf(idOf("bg")), 0, 0))
        arr.put(item("select", "weekday", idsOf("week"), X_WEEK, Y_DATE))
        arr.put(item("select", "month", idsOf("month"), X_MONTH, Y_DATE))
        arr.put(item("static", null, listOf(idOf("slash")), X_SLASH, Y_DATE))
        arr.put(item("select", "day", idsOf("day"), X_DAY, Y_DATE))
        arr.put(item("digits", "hour_hi", idsOf("big"), X_H_HI, Y_TIME))
        arr.put(item("digits", "hour_lo", idsOf("big"), X_H_LO, Y_TIME))
        arr.put(item("static", null, listOf(idOf("colon")), X_COLON, Y_TIME))
        arr.put(item("digits", "min_hi", idsOf("big"), X_M_HI, Y_TIME))
        arr.put(item("digits", "min_lo", idsOf("big"), X_M_LO, Y_TIME))
        if (!dim) {
            arr.put(item("static", null, listOf(idOf("icon_steps")), X_STEP_ICON, Y_BOTTOM))
            arr.put(item("group", "steps", idsOf("small"), X_STEPS, Y_BOTTOM + 1) {
                it.put("minus", idOf("minus"))
                it.put("slots", 6)
                it.put("advance", 20)
                it.put("align", "left")
            })
            arr.put(item("static", null, listOf(idOf("icon_battery")), X_BAT_ICON, Y_BOTTOM))
            arr.put(item("select", "battery_num", idsOf("battery"), X_BATTERY, Y_BOTTOM))
        }
        return JSONObject().put("name", sceneName).put("dim", dim).put("items", arr)
    }

    @Suppress("UNCHECKED_CAST")
    private fun renderPreview(sp: Sprites, dim: Boolean, hour: Int = 10, minute: Int = 8, month: Int = 12, day: Int = 22, week: Int = 1): Bitmap {
        val bmp = blank(W, H)
        val c = Canvas(bmp)
        c.drawColor(Color.BLACK)
        fun single(key: String): Bitmap = sp.bitmaps[key] as Bitmap
        fun list(key: String): List<Bitmap> = sp.bitmaps[key] as List<Bitmap>
        c.drawBitmap(single("bg"), 0f, 0f, null)
        c.drawBitmap(list("week")[week], X_WEEK.toFloat(), Y_DATE.toFloat(), null)
        c.drawBitmap(list("month")[month - 1], X_MONTH.toFloat(), Y_DATE.toFloat(), null)
        c.drawBitmap(single("slash"), X_SLASH.toFloat(), Y_DATE.toFloat(), null)
        c.drawBitmap(list("day")[day - 1], X_DAY.toFloat(), Y_DATE.toFloat(), null)
        val hh = String.format(Locale.US, "%02d%02d", hour, minute)
        c.drawBitmap(list("big")[hh[0] - '0'], X_H_HI.toFloat(), Y_TIME.toFloat(), null)
        c.drawBitmap(list("big")[hh[1] - '0'], X_H_LO.toFloat(), Y_TIME.toFloat(), null)
        c.drawBitmap(single("colon"), X_COLON.toFloat(), Y_TIME.toFloat(), null)
        c.drawBitmap(list("big")[hh[2] - '0'], X_M_HI.toFloat(), Y_TIME.toFloat(), null)
        c.drawBitmap(list("big")[hh[3] - '0'], X_M_LO.toFloat(), Y_TIME.toFloat(), null)
        if (!dim) {
            c.drawBitmap(single("icon_steps"), X_STEP_ICON.toFloat(), Y_BOTTOM.toFloat(), null)
            var x = X_STEPS
            for (ch in "8432") {
                c.drawBitmap(list("small")[ch - '0'], x.toFloat(), (Y_BOTTOM + 1).toFloat(), null)
                x += 20
            }
            c.drawBitmap(single("icon_battery"), X_BAT_ICON.toFloat(), Y_BOTTOM.toFloat(), null)
            c.drawBitmap(list("battery")[86], X_BATTERY.toFloat(), Y_BOTTOM.toFloat(), null)
        }
        return bmp
    }

    /** The preview image is 288x280: draw the square face scaled to 280x280, centred horizontally. */
    private fun fitPreview(src: Bitmap): Bitmap {
        val out = blank(288, 280)
        val c = Canvas(out)
        c.drawColor(Color.BLACK)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
        c.drawBitmap(src, Rect(0, 0, src.width, src.height), RectF(4f, 0f, 284f, 280f), paint)
        return out
    }

    /** view_img.bin uses a 480-px row stride and a 466x466 valid area at the top-left (468 rows). */
    private fun viewImgBitmap(preview: Bitmap): Bitmap {
        val out = blank(480, 468)
        val c = Canvas(out)
        c.drawColor(Color.BLACK)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
        c.drawBitmap(preview, Rect(0, 0, preview.width, preview.height), RectF(0f, 0f, 466f, 466f), paint)
        return out
    }

    fun build(
        name: String,
        accentHex: String = "22D3EE",
        bgHex: String = "060A13",
        suffix: String? = null,
    ): Built {
        val suffix10 = (suffix?.uppercase(Locale.US)
            ?: UUID.randomUUID().toString().replace("-", "").take(10).uppercase(Locale.US))
        require(suffix10.length == 10 && suffix10.all { it in '0'..'9' || it in 'A'..'F' }) {
            "suffix must be 10 uppercase hex chars"
        }
        val pkg = EngineWf.packageForSuffix(suffix10)
        val uuid = EngineWf.uuidForSuffix(suffix10)   // UUID is md5(packageName) per the package format
        val accent = parseColor(accentHex, Color.rgb(34, 211, 238))
        val bg = parseColor(bgHex, Color.rgb(6, 10, 19))
        val sceneName = "wf" + suffix10.take(6)

        val normal = buildSprites(accent, bg, dim = false)
        val aod = buildSprites(accent, bg, dim = true)
        val preview468 = renderPreview(normal, dim = false)
        val aod468 = renderPreview(aod, dim = true)
        val preview = fitPreview(preview468)
        val aodPreview = fitPreview(aod468)

        val mainJs = MAIN_JS
        val sceneMain = "var scene = " + buildScene(sceneName, normal, dim = false).toString() + ";\n"
        val sceneJsonAod = buildScene(sceneName, aod, dim = true).toString()
        // AOD script embeds its own scene so a cached js_asset.js (live layer) can never leak in.
        val mainJsAod = "var sceneAod = " + sceneJsonAod + ";\n" +
            Regex("\\bscene\\b").replace(MAIN_JS, "sceneAod")

        val entries = ArrayList<EngineWf.Entry>()
        fun put(path: String, data: ByteArray) { entries.add(EngineWf.Entry(path, data)) }

        val fontNames = listOf("font_cn0" to 0, "font_cn1" to 1, "font_cn2" to 2, "font_en" to 3)
        for ((fn, idx) in fontNames) put("bin/aod/$fn.bin", EngineWf.makeFontDescriptor(name, idx, 2))
        val jsFonts = listOf("js_font_cn" to 0, "js_font_en" to 3, "js_font_hk" to 1, "js_font_tw" to 2)
        for ((fn, idx) in jsFonts) put("bin/aod/res/string/$fn.bin", EngineWf.makeFontDescriptor(name, idx, 1))
        put("bin/aod/res/drawable/pic.bin", EngineWf.packAtlas(aod.pngs))
        put("bin/aod/script/js_asset.js", ("var scene = " + sceneJsonAod + ";\n").toByteArray(Charsets.UTF_8))
        put("bin/aod/script/main.js", mainJsAod.toByteArray(Charsets.UTF_8))
        put("bin/aod/setting.bin", EngineWf.makeSetting(uuid))
        for ((fn, idx) in fontNames) put("bin/$fn.bin", EngineWf.makeFontDescriptor(name, idx, 2))
        put("bin/preview.bin", EngineWf.makePreview(png(preview)))
        put("bin/res/drawable/pic.bin", EngineWf.packAtlas(normal.pngs))
        put("bin/script/js_asset.js", sceneMain.toByteArray(Charsets.UTF_8))
        put("bin/script/main.js", mainJs.toByteArray(Charsets.UTF_8))
        put("bin/setting.bin", EngineWf.makeSetting(uuid))
        val viewImg = viewImgBitmap(preview468)
        val vw = viewImg.width
        val vh = viewImg.height
        val pixels = IntArray(vw * vh)
        viewImg.getPixels(pixels, 0, vw, 0, 0, vw, vh)
        put("bin/view_img.bin", EngineWf.makeViewImg(pixels, vw, vh))

        val data = EngineWf.packBlock(entries, version = 1, sort = true)
        val info = EngineWf.validate(data, pkg + ".bin")
        return Built(data, png(preview), png(aodPreview), info, pkg, uuid, name)
    }

    private val MAIN_JS = """
require('js_asset.js');
// enginewf script face: time, date, steps, battery. API: View/Image/Watchface/Task.
var face = {
    name: scene.name,
    active: false,
    lastKey: '',
    onCreate: function(parent, w, h) {
        var page = View(parent, 0, 0, w, h);
        page.setLocalStyle({'main:default': {'bg-color': 0, 'border-side': 0, 'radius': 0, 'pad-all': 0}});
        this.wf = Watchface();
        this.slots = [];
        for (var i = 0; i < scene.items.length; i++) {
            var it = scene.items[i];
            var row = [], count = it.type === 'group' ? it.slots : 1;
            for (var j = 0; j < count; j++) {
                var im = Image(page, it.ids[Math.min(j, it.ids.length - 1)], it.x || 0, it.y || 0);
                row.push(im);
            }
            this.slots.push(row);
        }
        if (!scene.dim) {
            this.timer = Task(this, this.tick, 100, false);
            this.timer.suspend();
        }
        this.run(true);
        this.draw();
        return page;
    },
    run: function(show) {
        var next = !!(show && !scene.dim && this.wf.lcdStatus);
        if (this.active === next) return;
        this.active = next;
        this.lastKey = '';
        if (scene.dim) return;
        if (next) this.timer.resume(); else this.timer.suspend();
    },
    onDestory: function() { this.run(false); return 0; },
    onEvent: function(e) {
        switch (e) {
            case WindowEvent.winSuspended:
            case WindowEvent.winPush: this.run(false); return 0;
            case WindowEvent.winTop:
            case WindowEvent.winReenter:
            case WindowEvent.winAnimationDone:
            case WindowEvent.winResume: this.run(true); break;
            case WindowEvent.timeChange: this.lastKey = ''; break;
            case WindowEvent.minTimeout:
            case WindowEvent.winRepaint: break;
            default: return 0;
        }
        this.draw();
        return 0;
    },
    tick: function() {
        if (!this.active) return;
        if (!this.wf.lcdStatus) { this.run(false); return; }
        this.draw();
    },
    valid: function(v, lo, hi) { return typeof v === 'number' && isFinite(v) && v >= lo && v <= hi; },
    left: function(it, row, value) {
        if (value == null || value === '') { for (var i = 0; i < row.length; i++) row[i].visible = false; return; }
        var s = String(value), x = it.x, k = 0, i;
        for (i = 0; i < row.length; i++) row[i].visible = false;
        for (i = 0; i < s.length && k < row.length; i++, k++) {
            var ch = s.charAt(i), im = row[k];
            if (ch >= '0' && ch <= '9') {
                im.visible = true;
                im.setPic(it.ids[Number(ch)]);
                im.x = x; im.y = it.y;
                x += it.advance;
            } else if (ch === '-') {
                im.visible = true;
                im.setPic(it.minus);
                im.x = x; im.y = it.y;
                x += it.advance;
            } else {
                k--;
            }
        }
    },
    draw: function() {
        var f = this.wf, h = f.hour, m = f.min;
        var key = [this.active, f.lcdStatus, h, m, f.day, f.month, f.week, f.steps, f.battery].join('|');
        if (key === this.lastKey) return;
        this.lastKey = key;
        var hh = this.valid(h, 0, 23) ? (h < 10 ? '0' + h : String(h)) : '--';
        var mm = this.valid(m, 0, 59) ? (m < 10 ? '0' + m : String(m)) : '--';
        var time = hh + mm;
        for (var i = 0; i < scene.items.length; i++) {
            var it = scene.items[i], row = this.slots[i];
            if (it.type === 'static') continue;
            if (it.type === 'digits') {
                var idx = {'hour_hi': 0, 'hour_lo': 1, 'min_hi': 2, 'min_lo': 3}[it.key];
                var ch = time.charAt(idx);
                var ok = ch >= '0' && ch <= '9';
                row[0].visible = ok;
                if (ok) { row[0].setPic(it.ids[Number(ch)]); row[0].x = it.x; row[0].y = it.y; }
            } else if (it.type === 'select') {
                var sel = -1;
                if (it.key === 'weekday') sel = this.valid(f.week, 0, 6) ? f.week : -1;
                else if (it.key === 'month') sel = this.valid(f.month, 1, 12) ? f.month - 1 : -1;
                else if (it.key === 'day') sel = (this.valid(f.day, 1, 32) && f.day - 1 < it.ids.length) ? f.day - 1 : -1;
                else if (it.key === 'battery_num') sel = this.valid(f.battery, 0, 100) ? Math.round(f.battery) : -1;
                if (sel >= 0 && sel < it.ids.length) {
                    row[0].visible = true; row[0].setPic(it.ids[sel]); row[0].x = it.x; row[0].y = it.y;
                } else row[0].visible = false;
            } else if (it.type === 'group') {
                if (it.key === 'steps') {
                    this.left(it, row, this.valid(f.steps, 0, 999999) ? String(Math.floor(f.steps)) : '');
                }
            }
        }
    }
};
subwm.registerSubWindow(face);
face = null;
""".trimStart()
}

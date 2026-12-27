package com.getisolated.canvasos

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Liquid Glass baked on the CPU. Android 12 has no runtime shaders, but the
 * home background is a still picture, so the glass can be computed once per
 * picture and then shown as a plain bitmap.
 */
object LiquidGlass {

    /**
     * Bakes a glass slab covering [rect] (screen pixels) over [source], which the
     * screen shows centre-cropped, with [overlay] drawn on top of it in screen
     * coordinates. Inside, the picture is softly blurred and brightened; towards
     * the rim it is pulled in from beyond the edge, the way a thick rounded edge
     * refracts; the rim itself is a thin line lit from the top left and tinted
     * by what is behind it.
     */
    fun bake(source: Bitmap, screenW: Int, screenH: Int, rect: Rect, radius: Float, overlay: Drawable? = null): Bitmap {
        val w = rect.width()
        val h = rect.height()
        val zone = min(h * 0.26f, radius * 1.4f)    // refracting band along the rim
        val pull = zone * 0.9f                       // how far the rim reaches outside
        val blurR = 7
        val margin = (pull + blurR * 2 + 2).toInt()

        // The part of the screen around the slab, as the user sees it.
        val x0 = rect.left - margin
        val y0 = rect.top - margin
        val cw = w + margin * 2
        val ch = h + margin * 2
        val region = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(region)
        canvas.drawColor(Color.BLACK)
        canvas.translate(-x0.toFloat(), -y0.toFloat())
        val s = max(screenW / source.width.toFloat(), screenH / source.height.toFloat())
        val m = Matrix().apply {
            setScale(s, s)
            postTranslate((screenW - source.width * s) / 2, (screenH - source.height * s) / 2)
        }
        canvas.drawBitmap(source, m, Paint(Paint.FILTER_BITMAP_FLAG))
        overlay?.let { it.setBounds(0, 0, screenW, screenH); it.draw(canvas) }
        val src = IntArray(cw * ch)
        region.getPixels(src, 0, cw, 0, 0, cw, ch)
        region.recycle()
        repeat(2) { boxBlur(src, cw, ch, blurR) }

        val out = IntArray(w * h)
        val hw = w / 2f
        val hh = h / 2f
        val rimW = 2.2f
        for (j in 0 until h) {
            val py = j + 0.5f
            for (i in 0 until w) {
                val px = i + 0.5f
                // Signed distance to the rounded rectangle (negative inside).
                val qx = abs(px - hw) - (hw - radius)
                val qy = abs(py - hh) - (hh - radius)
                val ox = max(qx, 0f)
                val oy = max(qy, 0f)
                val sdf = sqrt(ox * ox + oy * oy) + min(max(qx, qy), 0f) - radius
                val a = (0.5f - sdf).coerceIn(0f, 1f)
                if (a <= 0f) continue
                val depth = -sdf
                var nx: Float
                var ny: Float
                if (qx > 0f && qy > 0f) {
                    val l = sqrt(ox * ox + oy * oy).coerceAtLeast(1e-3f)
                    nx = ox / l; ny = oy / l
                } else if (qx > qy) { nx = 1f; ny = 0f } else { nx = 0f; ny = 1f }
                if (px < hw) nx = -nx
                if (py < hh) ny = -ny

                val t = (1f - depth / zone).coerceIn(0f, 1f)
                val off = t * t * pull
                val c = sample(src, cw, ch, px + nx * off + margin, py + ny * off + margin)
                var r = Color.red(c).toFloat()
                var g = Color.green(c).toFloat()
                var b = Color.blue(c).toFloat()
                // A little milky and a little more saturated than what is behind.
                val luma = r * 0.3f + g * 0.59f + b * 0.11f
                r = luma + (r - luma) * 1.2f; g = luma + (g - luma) * 1.2f; b = luma + (b - luma) * 1.2f
                r = r * 0.86f + 30f; g = g * 0.86f + 30f; b = b * 0.86f + 30f

                // Specular rim: strongest where it faces the light (top left), a softer
                // reflection on the opposite side, tinted by the colour behind it.
                val facing = -(nx * 0.45f + ny * 0.9f)
                val light = 0.3f + 0.7f * max(facing, 0f) + 0.35f * max(-facing, 0f)
                if (depth < rimW) {
                    val k = (1f - depth / rimW).coerceIn(0f, 1f) * (0.35f + 0.6f * light)
                    r += (255f - r) * k; g += (255f - g) * k; b += (255f - b) * k
                }
                // Soft inner glow just inside the lit edge.
                if (depth < zone) {
                    val k = (1f - depth / zone) * 0.16f * max(facing, 0f)
                    r += (255f - r) * k; g += (255f - g) * k; b += (255f - b) * k
                }
                out[j * w + i] = Color.argb((a * 255).toInt(), clamp(r), clamp(g), clamp(b))
            }
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun clamp(v: Float) = v.toInt().coerceIn(0, 255)

    private fun sample(px: IntArray, w: Int, h: Int, x: Float, y: Float): Int =
        px[y.toInt().coerceIn(0, h - 1) * w + x.toInt().coerceIn(0, w - 1)]

    /** Separable box blur in place; three channels, opaque output. [tmp] is scratch space, for a caller that blurs often. */
    fun boxBlur(px: IntArray, w: Int, h: Int, r: Int, tmp: IntArray = IntArray(px.size)) {
        pass(px, tmp, w, h, r, horizontal = true)
        pass(tmp, px, w, h, r, horizontal = false)
    }

    private fun pass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val lines = if (horizontal) h else w
        val len = if (horizontal) w else h
        val div = r * 2 + 1
        for (line in 0 until lines) {
            fun at(k: Int): Int {
                val p = k.coerceIn(0, len - 1)
                return if (horizontal) src[line * w + p] else src[p * w + line]
            }
            var sr = 0; var sg = 0; var sb = 0
            for (k in -r..r) { val c = at(k); sr += (c shr 16) and 255; sg += (c shr 8) and 255; sb += c and 255 }
            for (k in 0 until len) {
                val idx = if (horizontal) line * w + k else k * w + line
                dst[idx] = (0xFF shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                val add = at(k + r + 1)
                val sub = at(k - r)
                sr += ((add shr 16) and 255) - ((sub shr 16) and 255)
                sg += ((add shr 8) and 255) - ((sub shr 8) and 255)
                sb += (add and 255) - (sub and 255)
            }
        }
    }
}

/** A blurred picture of part of the home scene at [scale], and where it starts in the scene's coordinates. */
class GlassSample(val bmp: Bitmap, val x: Float, val y: Float, val scale: Float)

/**
 * Samples the home scene behind a region, for [LiveGlass]: the scene drawn at a quarter of its
 * size, with [hidden] views left out (the glass itself must not see itself), then blurred. On
 * the UI thread, a few milliseconds for a corner of the screen.
 */
object SceneGlass {
    const val SCALE = 0.25f

    /** [draw] draws the scene; by default as it is, or as it will be at the end of a fade ([LiveGlass.follow]). */
    fun sample(scene: View, region: Rect, hidden: List<View>, draw: (Canvas) -> Unit = { scene.draw(it) }): GlassSample? {
        if (scene.width == 0 || region.isEmpty) return null
        val w = (region.width() * SCALE).toInt().coerceAtLeast(1)
        val h = (region.height() * SCALE).toInt().coerceAtLeast(1)
        // Alpha, not visibility: hiding a view takes the focus from its descendants (the capsule's).
        val was = hidden.map { it.alpha }
        hidden.forEach { it.alpha = 0f }
        val bmp = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                Canvas(it).apply {
                    drawColor(Color.BLACK)
                    scale(SCALE, SCALE)
                    translate(-region.left.toFloat(), -region.top.toFloat())
                    draw(this)
                }
            }
        } catch (e: RuntimeException) {
            return null
        } finally {
            hidden.forEachIndexed { i, v -> v.alpha = was[i] }
        }
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        repeat(3) { LiquidGlass.boxBlur(px, w, h, 7) }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        bmp.prepareToDraw()
        return GlassSample(bmp, region.left.toFloat(), region.top.toFloat(), SCALE)
    }
}

/**
 * The Control Center's live glass for a view outside the panel: its share of a blurred sample of
 * the scene ([SceneGlass]), toned and washed, a sheen across the top, a lit rim, and a pooled
 * glow that swells in when focused ([light]). Without a sample yet, a flat translucent shape.
 * The same drawing as the panel's controls, so the two read as one material.
 */
class LiveGlass(private val owner: View, private val root: View, var radius: Float, private val sample: () -> GlassSample?) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val rect = RectF()
    private val ownerToRoot = Matrix()
    private val rootToOwner = Matrix()
    private val m = Matrix()
    private var sheen: Shader? = null
    private var rim: Shader? = null
    private var spot: Shader? = null
    private var shader: BitmapShader? = null
    private var shaderOf: Bitmap? = null
    /** The sample before the current one, drawn under it while [mix] rises: a new picture fades in rather than snaps. */
    private var prevShader: BitmapShader? = null
    private var prevOf: GlassSample? = null
    private var mix = 1f
    private val mixTween = Tween()
    /** How the next sample fades in: set by [follow] to match a fade of the screen, else [MIX_MS] and the ease. */
    private var nextMs = MIX_MS
    private var nextCurve: android.animation.TimeInterpolator = Motion.ease

    /**
     * The next sample is of the screen as it will be after a fade of [ms] on [curve] (the
     * wallpaper's crossfade, the shelf's, the lyrics' shade): the glass fades to it in step.
     */
    fun follow(ms: Long, curve: android.animation.TimeInterpolator) {
        nextMs = ms
        nextCurve = curve
    }
    private val litTween = Tween()
    /** 0 = resting, 1 = focused. */
    var lit = 0f
        set(value) { field = value; invalidateSelf() }
    private val r get() = minOf(radius, bounds.width() / 2f, bounds.height() / 2f)

    fun light(on: Boolean) {
        val from = lit
        litTween.start(if (on) 280 else 200) { f -> lit = lerp(from, if (on) 1f else 0f, f) }
    }

    override fun onBoundsChange(b: Rect) {
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val x = b.left.toFloat()
        val y = b.top.toFloat()
        sheen = LinearGradient(x, y, x, y + h, intArrayOf(Color.argb(70, 255, 255, 255), Color.argb(0, 255, 255, 255)), floatArrayOf(0f, 0.55f), Shader.TileMode.CLAMP)
        rim = LinearGradient(x, y, x + w, y + h,
            intArrayOf(Color.WHITE, Color.argb(40, 255, 255, 255), Color.argb(40, 255, 255, 255), Color.argb(170, 255, 255, 255)),
            floatArrayOf(0f, 0.35f, 0.65f, 1f), Shader.TileMode.CLAMP)
        spot = RadialGradient(x + w * 0.3f, y + h * 0.1f, maxOf(w, h) * 0.95f, intArrayOf(Color.argb(120, 255, 255, 255), Color.argb(0, 255, 255, 255)), null, Shader.TileMode.CLAMP)
    }

    /** Maps the owner's own coordinates to the root's, through every scale and translation on the way. */
    private fun toRoot(out: Matrix) {
        out.reset()
        var cur: View = owner
        while (cur !== root) {
            out.postConcat(cur.matrix)
            val p = cur.parent as? View ?: break
            out.postTranslate((cur.left - p.scrollX).toFloat(), (cur.top - p.scrollY).toFloat())
            cur = p
        }
    }

    override fun draw(c: Canvas) {
        rect.set(bounds)
        val r = r
        val s = sample()
        if (s != null) {
            if (shaderOf !== s.bmp) {
                // A new sample: the one on screen stays under it and fades out. One arriving while a
                // fade still runs (the shelf's picture and the shelf itself, a moment apart) starts
                // a fresh fade from the sample that was reaching full strength.
                if (shaderOf != null) {
                    mixTween.cancel()
                    prevShader = shader
                    prevOf = lastSample
                    mix = 0f
                    val from = 0f
                    val ms = nextMs
                    val curve = nextCurve
                    nextMs = MIX_MS
                    nextCurve = Motion.ease
                    if (ms <= 0L) mix = 1f
                    else mixTween.start(ms, curve) { f -> mix = lerp(from, 1f, f); invalidateSelf(); owner.invalidate() }
                }
                shaderOf = s.bmp
                shader = BitmapShader(s.bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            }
            lastSample = s
            toRoot(ownerToRoot)
            ownerToRoot.invert(rootToOwner)
            glassPaint.colorFilter = body(lit)
            val p = prevOf
            val ps = prevShader
            if (p != null && ps != null && mix < 1f) {
                drawSample(c, ps, p, r, 255)
                drawSample(c, shader!!, s, r, (255 * mix).toInt().coerceIn(0, 255))
            } else {
                prevOf = null
                prevShader = null
                drawSample(c, shader!!, s, r, 255)
            }
        } else {
            paint.shader = null
            paint.color = Color.argb((90 + WASH * lit).toInt().coerceAtMost(255), 48, 52, 58)
            c.drawRoundRect(rect, r, r, paint)
        }
        paint.color = Color.WHITE
        paint.shader = sheen
        paint.alpha = (110 + 145 * lit).toInt()
        c.drawRoundRect(rect, r, r, paint)
        if (lit > 0f) {
            paint.shader = spot
            paint.alpha = (255 * lit).toInt()
            c.drawRoundRect(rect, r, r, paint)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = owner.dp(1f + 0.6f * lit).toFloat()
        paint.alpha = (150 + 105 * lit).toInt()
        paint.shader = rim
        val inset = paint.strokeWidth / 2
        rect.inset(inset, inset)
        c.drawRoundRect(rect, r, r, paint)
        paint.shader = null
        paint.alpha = 255
        paint.style = Paint.Style.FILL
    }

    private var lastSample: GlassSample? = null

    private fun drawSample(c: Canvas, sh: BitmapShader, s: GlassSample, r: Float, alpha: Int) {
        m.setScale(1f / s.scale, 1f / s.scale)
        m.postTranslate(s.x, s.y)
        m.postConcat(rootToOwner)
        sh.setLocalMatrix(m)
        glassPaint.shader = sh
        glassPaint.alpha = alpha
        c.drawRoundRect(rect, r, r, glassPaint)
        glassPaint.alpha = 255
    }

    override fun getOutline(outline: android.graphics.Outline) = outline.setRoundRect(bounds, r)
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        /** How much white the focused glass takes on. */
        private const val WASH = 140
        /** A new sample fades in over this long. */
        private const val MIX_MS = 320L
        private val toneMatrix = ColorMatrix().apply {
            setSaturation(1.5f)
            postConcat(ColorMatrix(floatArrayOf(0.88f, 0f, 0f, 0f, 22f, 0f, 0.88f, 0f, 0f, 22f, 0f, 0f, 0.88f, 0f, 22f, 0f, 0f, 0f, 1f, 0f)))
        }
        private val bodies = HashMap<Int, ColorMatrixColorFilter>()

        /** The blurred picture's tone: a black wash at rest, white as it lights up, in 17 steps. */
        private fun body(lit: Float): ColorMatrixColorFilter {
            val step = (lit * 16).toInt().coerceIn(0, 16)
            return bodies.getOrPut(step) {
                val l = step / 16f
                val black = 34f * (1f - l) / 255f
                val white = (10f + WASH * l) / 255f
                val k = (1f - black) * (1f - white)
                val o = 255f * white
                ColorMatrixColorFilter(ColorMatrix(toneMatrix).apply {
                    postConcat(ColorMatrix(floatArrayOf(k, 0f, 0f, 0f, o, 0f, k, 0f, 0f, o, 0f, 0f, k, 0f, o, 0f, 0f, 0f, 1f, 0f)))
                })
            }
        }
    }
}

/**
 * Local addition: [LiquidGlass.bake]'s slab over a picture that moves, the film behind Home. The
 * same glass, split so that it can be made again for every frame: what never changes is worked
 * out once ([prepare]: where each point of the slab looks through to, with the rim's pull, and
 * the rim's light as a picture of its own), and a frame then only costs a blur and a look-up
 * ([bake], at half size: the inside of the slab is blurred anyway, and the sharp rim is not
 * part of it). Drawn over the dock's still glass, as much as [strength] says.
 */
class LiveSlab(private val w: Int, private val h: Int, private val radius: Float) : Drawable() {
    // As in LiquidGlass.bake.
    private val zone = min(h * 0.26f, radius * 1.4f)
    private val pull = zone * 0.9f
    /** How far around the slab the picture is needed, in screen px: what the rim pulls in, and the blur. */
    val margin = (pull + 7 * 2 + 2).toInt()
    /** The size the picture of the slab's region (the slab and [margin] around it) is wanted at, for [bake]. */
    val srcW = (w + margin * 2) / 2
    val srcH = (h + margin * 2) / 2
    private val bw = w / 2
    private val bh = h / 2
    private val src = IntArray(srcW * srcH)
    private val tmp = IntArray(srcW * srcH)
    private val out = IntArray(bw * bh)
    /** For each point of the body, the point of the region's picture it shows. */
    private var look: IntArray? = null
    /** Three bodies, written in turn: the one on screen is never the one being written. */
    private val ring = Array(3) { Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888) }
    private var next = 0

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val rect = RectF()
    private val m = Matrix()
    @Volatile private var rim: Bitmap? = null
    private var body: BitmapShader? = null

    /** 0 to 1: how much of the film shows over the still wallpaper (its fade in and out). */
    var strength = 0f
        set(v) { if (field != v) { field = v; invalidateSelf() } }
    /** No body at all, only the rim and a breath of white: for a film whose picture cannot be copied. In step by construction. */
    var seeThrough = false
        set(v) { if (field != v) { field = v; invalidateSelf() } }

    /** Works out what does not change from frame to frame. Once, off the main thread, before [bake]. */
    fun prepare() {
        val idx = IntArray(bw * bh)
        val hw = w / 2f
        val hh = h / 2f
        val kx = srcW / (w + margin * 2f)
        val ky = srcH / (h + margin * 2f)
        // The signed distance to the slab's edge and the way out of it, as LiquidGlass.bake has them.
        fun at(px: Float, py: Float, use: (depth: Float, a: Float, nx: Float, ny: Float) -> Unit) {
            val qx = abs(px - hw) - (hw - radius)
            val qy = abs(py - hh) - (hh - radius)
            val ox = max(qx, 0f)
            val oy = max(qy, 0f)
            val sdf = sqrt(ox * ox + oy * oy) + min(max(qx, qy), 0f) - radius
            var nx: Float
            var ny: Float
            if (qx > 0f && qy > 0f) {
                val l = sqrt(ox * ox + oy * oy).coerceAtLeast(1e-3f)
                nx = ox / l; ny = oy / l
            } else if (qx > qy) { nx = 1f; ny = 0f } else { nx = 0f; ny = 1f }
            if (px < hw) nx = -nx
            if (py < hh) ny = -ny
            use(-sdf, (0.5f - sdf).coerceIn(0f, 1f), nx, ny)
        }
        for (j in 0 until bh) for (i in 0 until bw) {
            val px = (i + 0.5f) * w / bw
            val py = (j + 0.5f) * h / bh
            at(px, py) { depth, _, nx, ny ->
                val t = (1f - depth / zone).coerceIn(0f, 1f)
                val off = t * t * pull
                val sx = ((px + nx * off + margin) * kx).toInt().coerceIn(0, srcW - 1)
                val sy = ((py + ny * off + margin) * ky).toInt().coerceIn(0, srcH - 1)
                idx[j * bw + i] = sy * srcW + sx
            }
        }
        // The specular rim and the glow inside it: white, as strong as bake blends it in.
        val light = IntArray(w * h)
        val rimW = 2.2f
        for (j in 0 until h) for (i in 0 until w) {
            at(i + 0.5f, j + 0.5f) { depth, a, nx, ny ->
                if (a > 0f) {
                    val facing = -(nx * 0.45f + ny * 0.9f)
                    val lit = 0.3f + 0.7f * max(facing, 0f) + 0.35f * max(-facing, 0f)
                    val k1 = if (depth < rimW) (1f - depth / rimW).coerceIn(0f, 1f) * (0.35f + 0.6f * lit) else 0f
                    val k2 = if (depth < zone) (1f - depth / zone) * 0.16f * max(facing, 0f) else 0f
                    val k = (1f - (1f - k1) * (1f - k2)) * a
                    light[j * w + i] = Color.argb((k * 255).toInt().coerceIn(0, 255), 255, 255, 255)
                }
            }
        }
        look = idx
        rim = Bitmap.createBitmap(light, w, h, Bitmap.Config.ARGB_8888).also { it.prepareToDraw() }
    }

    /**
     * The slab's body over [region], the picture behind the slab and [margin] around it at
     * [srcW] × [srcH]: softly blurred, pulled in at the rim, a little milky and a little more
     * saturated, as LiquidGlass.bake tones it. Off the main thread; a few milliseconds.
     */
    fun bake(region: Bitmap): Bitmap {
        val idx = look ?: return ring[next]
        region.getPixels(src, 0, srcW, 0, 0, srcW, srcH)
        // Radius 7 twice at full size is 3 twice at half.
        repeat(2) { LiquidGlass.boxBlur(src, srcW, srcH, 3, tmp) }
        for (k in out.indices) {
            val c = src[idx[k]]
            val r = (c shr 16) and 255
            val g = (c shr 8) and 255
            val b = c and 255
            val luma = (r * 77 + g * 150 + b * 29) shr 8
            // (luma + (x - luma) * 1.2) * 0.86 + 30, in 1/256ths.
            val base = luma * 220 + 7680
            out[k] = (0xFF shl 24) or
                (((base + (r - luma) * 264) shr 8).coerceIn(0, 255) shl 16) or
                (((base + (g - luma) * 264) shr 8).coerceIn(0, 255) shl 8) or
                ((base + (b - luma) * 264) shr 8).coerceIn(0, 255)
        }
        val b = ring[next]
        next = (next + 1) % ring.size
        b.setPixels(out, 0, bw, 0, 0, bw, bh)
        return b
    }

    /** Puts a body from [bake] on screen. */
    fun show(b: Bitmap) {
        body = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        invalidateSelf()
    }

    /** The film is gone: its last picture is not kept for the next one. */
    fun clear() {
        body = null
        invalidateSelf()
    }

    override fun draw(c: Canvas) {
        val alpha = (strength * 255).toInt()
        val sh = body
        if (alpha <= 0 || (sh == null && !seeThrough)) return
        rect.set(bounds)
        if (seeThrough) {
            paint.shader = null
            paint.color = Color.argb(alpha * 30 / 255, 255, 255, 255)
        } else {
            m.setScale(rect.width() / bw, rect.height() / bh)
            m.postTranslate(rect.left, rect.top)
            sh!!.setLocalMatrix(m)
            paint.shader = sh
            paint.alpha = alpha
        }
        c.drawRoundRect(rect, radius, radius, paint)
        paint.shader = null
        paint.alpha = alpha
        rim?.let { c.drawBitmap(it, null, rect, paint) }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/**
 * Local addition: what [Frost] shows of the picture behind Home, for the whole screen at once: a
 * wash of its colours, soft enough that nothing in it keeps an edge. The picture (the wallpaper,
 * or a frame of the film over it) is read 128 pixels wide, averaged down to 64 × 36, blurred,
 * and spread smooth to 256 × 144, which the screen then stretches. A new wash fades in over the
 * one shown. [render] and [renderStill] off the main thread, everything else on it.
 */
object FrostField {
    /** The size the picture is read at ([render]'s source). */
    const val GRAB_W = 128
    const val GRAB_H = 72
    private const val W = 64
    private const val H = 36
    private const val WASH_W = 256
    private const val WASH_H = 144

    var screenW = 1920
    var screenH = 1080

    /** Four, written in turn: the two on screen (one fading over the other) and one on its way stay untouched. */
    private val ring by lazy { Array(4) { Bitmap.createBitmap(WASH_W, WASH_H, Bitmap.Config.ARGB_8888) } }
    private var next = 0
    private val grab = IntArray(GRAB_W * GRAB_H)
    private val small = IntArray(W * H)
    private val smallTmp = IntArray(W * H)
    private val wash = IntArray(WASH_W * WASH_H)
    private val washTmp = IntArray(WASH_W * WASH_H)
    private val stillGrab by lazy { Bitmap.createBitmap(GRAB_W, GRAB_H, Bitmap.Config.ARGB_8888) }

    /** The wash on screen and the one it fades in over; [stamp] changes with each (the bitmaps are reused). */
    var cur: Bitmap? = null
        private set
    var prev: Bitmap? = null
        private set
    var stamp = 0
        private set
    private var shownAt = 0L
    private var fadeMs = 1L
    /** Every [Frost], to redraw them when the wash changes. */
    val frosts = java.util.WeakHashMap<Frost, Unit>()

    /** How far the current wash has faded in, 0 to 1. */
    fun mix(): Float = ((android.os.SystemClock.uptimeMillis() - shownAt).toFloat() / fadeMs).coerceIn(0f, 1f)

    /** Shows [w] (from [render]), fading in over [ms]. */
    fun show(w: Bitmap, ms: Long) {
        prev = cur
        cur = w
        stamp++
        shownAt = android.os.SystemClock.uptimeMillis()
        fadeMs = ms.coerceAtLeast(1)
        frosts.keys.forEach { it.changed() }
    }

    /** The wash of [picture] as Home shows it, centre-cropped to the screen. */
    @Synchronized
    fun renderStill(picture: Bitmap): Bitmap {
        val s = max(GRAB_W / picture.width.toFloat(), GRAB_H / picture.height.toFloat())
        val m = Matrix().apply {
            setScale(s, s)
            postTranslate((GRAB_W - picture.width * s) / 2, (GRAB_H - picture.height * s) / 2)
        }
        Canvas(stillGrab).drawBitmap(picture, m, Paint(Paint.FILTER_BITMAP_FLAG))
        return render(stillGrab)
    }

    /** The wash of [src], the whole screen's picture at [GRAB_W] × [GRAB_H]. A few milliseconds. */
    @Synchronized
    fun render(src: Bitmap): Bitmap {
        src.getPixels(grab, 0, GRAB_W, 0, 0, GRAB_W, GRAB_H)
        for (y in 0 until H) for (x in 0 until W) {
            var r = 0; var g = 0; var b = 0
            for (j in 0 until 2) for (i in 0 until 2) {
                val c = grab[(y * 2 + j) * GRAB_W + x * 2 + i]
                r += (c shr 16) and 255; g += (c shr 8) and 255; b += c and 255
            }
            small[y * W + x] = (0xFF shl 24) or ((r / 4) shl 16) or ((g / 4) shl 8) or (b / 4)
        }
        repeat(2) { LiquidGlass.boxBlur(small, W, H, 1, smallTmp) }
        for (j in 0 until WASH_H) {
            val fy = ((j + 0.5f) * H / WASH_H - 0.5f).coerceIn(0f, H - 1f)
            val y0 = fy.toInt().coerceAtMost(H - 2)
            val ty = fy - y0
            for (i in 0 until WASH_W) {
                val fx = ((i + 0.5f) * W / WASH_W - 0.5f).coerceIn(0f, W - 1f)
                val x0 = fx.toInt().coerceAtMost(W - 2)
                val tx = fx - x0
                val a = small[y0 * W + x0]; val b = small[y0 * W + x0 + 1]
                val c = small[(y0 + 1) * W + x0]; val d = small[(y0 + 1) * W + x0 + 1]
                val w00 = (1 - tx) * (1 - ty); val w10 = tx * (1 - ty); val w01 = (1 - tx) * ty; val w11 = tx * ty
                var r = ((a shr 16) and 255) * w00 + ((b shr 16) and 255) * w10 + ((c shr 16) and 255) * w01 + ((d shr 16) and 255) * w11
                var g = ((a shr 8) and 255) * w00 + ((b shr 8) and 255) * w10 + ((c shr 8) and 255) * w01 + ((d shr 8) and 255) * w11
                var bl = (a and 255) * w00 + (b and 255) * w10 + (c and 255) * w01 + (d and 255) * w11
                // A little more colour than the picture: the tint over it takes most of it away again.
                val luma = r * 0.3f + g * 0.59f + bl * 0.11f
                r = luma + (r - luma) * SATURATION; g = luma + (g - luma) * SATURATION; bl = luma + (bl - luma) * SATURATION
                wash[j * WASH_W + i] = Color.rgb(r.toInt().coerceIn(0, 255), g.toInt().coerceIn(0, 255), bl.toInt().coerceIn(0, 255))
            }
        }
        repeat(2) { LiquidGlass.boxBlur(wash, WASH_W, WASH_H, 3, washTmp) }
        val out = ring[next]
        next = (next + 1) % ring.size
        out.setPixels(wash, 0, WASH_W, 0, 0, WASH_W, WASH_H)
        return out
    }

    private const val SATURATION = 1.35f
}

/**
 * Local addition: a small piece of smoked, frosted glass: the pill a focused tile's name stands
 * on. The dock's own glass is clear, which white text cannot be read on over sand or sky; this
 * one shows what is behind only as a wash of its colours ([FrostField]) under a dark tint
 * ([tint]) that carries most of the look, so the name reads over any picture or film. A line of
 * light along the top edge, a darker one along the bottom, and fine noise so nothing in it bands.
 */
class Frost(private val owner: View, var radius: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val rect = RectF()
    private val loc = IntArray(2)
    private val m = Matrix()
    private var edge: Shader? = null
    private var sheen: Shader? = null
    private var curStamp = -1
    private var curShader: BitmapShader? = null
    private var prevShader: BitmapShader? = null
    private val hairline = owner.resources.displayMetrics.density * 0.75f
    private var waiting = false
    private val redraw = Runnable { waiting = false; invalidateSelf() }

    init { FrostField.frosts[this] = Unit }

    /** A new wash is up ([FrostField.show]). */
    fun changed() {
        waiting = false
        invalidateSelf()
    }

    override fun onBoundsChange(b: Rect) {
        val x = b.left.toFloat()
        val top = b.top.toFloat()
        val bottom = b.bottom.toFloat()
        if (bottom <= top) return
        edge = LinearGradient(x, top, x, bottom,
            intArrayOf(Color.argb(120, 255, 255, 255), Color.argb(34, 255, 255, 255), Color.argb(16, 255, 255, 255), Color.argb(80, 0, 0, 0)),
            floatArrayOf(0f, 0.3f, 0.7f, 1f), Shader.TileMode.CLAMP)
        sheen = LinearGradient(x, top, x, bottom, intArrayOf(Color.argb(20, 255, 255, 255), Color.argb(0, 255, 255, 255)), floatArrayOf(0f, 0.6f), Shader.TileMode.CLAMP)
    }

    override fun draw(c: Canvas) {
        rect.set(bounds)
        val r = minOf(radius, rect.width() / 2f, rect.height() / 2f)
        val f = FrostField
        paint.style = Paint.Style.FILL
        paint.shader = null
        // The tint alone, opaque: all there is before the first wash.
        paint.color = tint or (0xFF shl 24)
        c.drawRoundRect(rect, r, r, paint)
        val cur = f.cur
        if (cur != null) {
            if (curStamp != f.stamp) {
                // The wash that was on screen stays under the new one while it fades in.
                prevShader = if (curStamp == f.stamp - 1) curShader else f.prev?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
                curShader = BitmapShader(cur, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                curStamp = f.stamp
            }
            // This glass's share of the screen's wash.
            owner.getLocationInWindow(loc)
            m.setScale(f.screenW / cur.width.toFloat(), f.screenH / cur.height.toFloat())
            m.postTranslate(-loc[0].toFloat(), -loc[1].toFloat())
            val mix = f.mix()
            val ps = prevShader
            if (mix < 1f && ps != null) {
                wash(c, ps, r, 255)
                wash(c, curShader!!, r, (mix * 255).toInt())
                // Followed in steps too small to see, not on every frame: the screen is not kept busy for it.
                if (!waiting) { waiting = true; scheduleSelf(redraw, android.os.SystemClock.uptimeMillis() + STEP_MS) }
            } else {
                prevShader = null
                wash(c, curShader!!, r, 255)
            }
            paint.shader = null
            paint.color = tint
            c.drawRoundRect(rect, r, r, paint)
        }
        paint.color = Color.WHITE
        paint.shader = sheen
        c.drawRoundRect(rect, r, r, paint)
        paint.shader = noise
        c.drawRoundRect(rect, r, r, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = hairline
        paint.shader = edge
        rect.inset(hairline / 2, hairline / 2)
        c.drawRoundRect(rect, r, r, paint)
        paint.shader = null
        paint.style = Paint.Style.FILL
    }

    private fun wash(c: Canvas, sh: BitmapShader, r: Float, alpha: Int) {
        sh.setLocalMatrix(m)
        paint.shader = sh
        paint.alpha = alpha
        c.drawRoundRect(rect, r, r, paint)
        paint.alpha = 255
    }

    override fun getOutline(outline: android.graphics.Outline) = outline.setRoundRect(bounds, minOf(radius, bounds.width() / 2f, bounds.height() / 2f))
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        /** The smoked tint over the wash; its alpha is how much of the glass is the tint ([Prefs.frostTint]). */
        const val TINT = 0xA61C2028.toInt()
        @Volatile var tint = TINT
        /** A wash fading in is redrawn this often. */
        private const val STEP_MS = 33L

        /** Fine light and dark specks, a level or two either way: they break up the bands of a smooth gradient. */
        private val noise: Shader by lazy {
            val rnd = java.util.Random(11)
            val n = 128
            val px = IntArray(n * n) {
                val v = rnd.nextGaussian().coerceIn(-2.0, 2.0)
                val a = (abs(v) * 5).toInt()
                if (v >= 0) Color.argb(a, 255, 255, 255) else Color.argb(a, 0, 0, 0)
            }
            BitmapShader(Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888), Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        }
    }
}

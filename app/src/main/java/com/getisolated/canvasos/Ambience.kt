package com.getisolated.canvasos

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.Shader
import android.os.Handler
import android.util.Log
import android.view.PixelCopy
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import java.io.File
import java.util.Random

/**
 * Local addition: a looping video behind Home, over the still wallpaper, and a film-grain layer
 * over both.
 *
 * The films are the .mp4 files in the app's external "live" folder
 * (/sdcard/Android/data/<package>/files/live), copied there over adb; nothing is downloaded.
 * With no file there, or with [Prefs.liveWall] off, Home shows the still wallpaper as before.
 * The player exists only while Home is in front, so the video decoder is free for other apps.
 */
class LiveBackground(private val ctx: Context) {
    val view = TextureView(ctx).apply { alpha = 0f; isOpaque = true }
    @Volatile private var player: ExoPlayer? = null
    /** The playing film's size in its own pixels, and a handle on where its frames arrive, for [copy]. */
    @Volatile private var filmW = 0
    @Volatile private var filmH = 0
    private var surface: Surface? = null
    private var surfaceOf: SurfaceTexture? = null
    /** A film's picture is up (or fading in), not on its way out before the next one. */
    private var lit = false
    /** Films play this much slower than they were shot ([Prefs.liveSpeed]); read when the player starts. */
    var speed = 0.75f
    /** A film's first picture is on screen: Home's glass takes its colours from it ([copy]). */
    var onShown: (() -> Unit)? = null
    /** The film's picture is fading in or out over the still wallpaper, or gone ([view]'s alpha changed). */
    var onAlpha: (() -> Unit)? = null

    val showing get() = player != null && lit

    /**
     * Stands in for the film where it cannot be drawn: the scene drawn off screen for the Control
     * Center's and the small player's glass ([SceneGlass]), which would otherwise show the still
     * wallpaper under the film. The film's colours, as soft as [Frost] has them.
     */
    val standIn: View = object : View(ctx) {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val dst = Rect()
        override fun onDraw(canvas: Canvas) {
            if (canvas.isHardwareAccelerated || !showing) return
            dst.set(0, 0, width, height)
            FrostField.cur?.let { canvas.drawBitmap(it, null, dst, paint) }
        }
    }

    /** Between films, the picture fades through the still wallpaper: down just before one ends, up once the next shows. */
    private val watch = object : Runnable {
        override fun run() {
            val p = player ?: return
            val length = p.duration
            val at = p.currentPosition
            if (lit && length > 5_000 && (length - at) / speed < FADE_OUT_MS + WATCH_MS + 50) {
                lit = false
                fade(0f, FADE_OUT_MS)
            } else if (!lit && view.alpha == 0f && p.isPlaying && at in 700..3_000) {
                // A film that started over without announcing a first picture.
                fadeIn()
            }
            view.postDelayed(this, WATCH_MS)
        }
    }

    private fun fadeIn() {
        lit = true
        fade(1f, 900)
        onShown?.invoke()
    }

    private fun fade(to: Float, ms: Long) {
        view.animate().alpha(to).setDuration(ms).setUpdateListener { onAlpha?.invoke() }.withEndAction { onAlpha?.invoke() }.start()
    }

    fun start() {
        if (player != null) return
        val films = films(ctx)
        if (films.isEmpty()) return
        val p = ExoPlayer.Builder(ctx).build()
        p.volume = 0f
        // Silent anyway: without the sound track nothing has to be stretched to the slower speed.
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
        p.setPlaybackSpeed(speed)
        p.repeatMode = Player.REPEAT_MODE_ALL
        p.shuffleModeEnabled = films.size > 2
        p.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
        p.setVideoTextureView(view)
        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (player === p) fadeIn()
            }

            override fun onVideoSizeChanged(size: VideoSize) {
                filmW = size.width
                filmH = size.height
            }

            override fun onPlayerError(error: PlaybackException) {
                // A film this TV cannot play: back to the still wallpaper, without a retry loop.
                Log.w("LiveBackground", "film failed", error)
                stop()
            }
        })
        p.setMediaItems(films.map { MediaItem.fromUri(android.net.Uri.fromFile(it)) })
        p.prepare()
        p.play()
        player = p
        view.postDelayed(watch, WATCH_MS)
    }

    fun stop() {
        view.removeCallbacks(watch)
        view.animate().cancel()
        view.alpha = 0f
        lit = false
        player?.release()
        player = null
        filmW = 0
        onAlpha?.invoke()
    }

    /**
     * Copies the film's latest frame into [into], scaled to fit: all of it, or the part behind
     * [src] (in the screen's pixels; the film fills the screen). Read back from where the frames
     * arrive, by the render thread: the main thread has no part in it, so call it from another
     * one, [on], where [done] then says whether [into] holds the picture.
     */
    fun copy(src: Rect?, into: Bitmap, on: Handler, done: (Boolean) -> Unit) {
        val st = view.surfaceTexture
        val w = filmW
        val h = filmH
        val vw = view.width
        val vh = view.height
        if (player == null || st == null || w == 0 || vw == 0 || vh == 0) { done(false); return }
        try {
            if (surfaceOf !== st || surface?.isValid != true) {
                surface?.release()
                surface = Surface(st)
                surfaceOf = st
            }
            val part = src?.let { Rect(it.left * w / vw, it.top * h / vh, it.right * w / vw, it.bottom * h / vh) }
            PixelCopy.request(surface!!, part, into, { result -> done(result == PixelCopy.SUCCESS) }, on)
        } catch (e: RuntimeException) {
            done(false)
        }
    }

    companion object {
        private const val FADE_OUT_MS = 400L
        private const val WATCH_MS = 200L
        private val FILMS = listOf(".mp4", ".mov", ".m4v")

        fun films(ctx: Context): List<File> =
            ctx.getExternalFilesDir("live")?.listFiles { f -> f.isFile && FILMS.any { f.name.endsWith(it, true) } }
                ?.sortedBy { it.name }.orEmpty()
    }
}

/**
 * Local addition: fine, moving film grain over the wallpaper. One tile of grey noise, one device
 * pixel per texel (the view and the shader are never scaled), repeated and shifted to a new
 * random place on every film frame, 24 times a second, so it reads as a shimmer and not as dots
 * crawling. Most of the tile is next to nothing and a few specks are stronger, each softened
 * into its neighbours: the noise is made at twice the size and filtered down. Luminance only.
 * It moves only while Home is in front ([running]).
 */
class GrainView(ctx: Context) : View(ctx) {
    private val rnd = Random(7)
    private val paint = Paint()
    private var dx = 0f
    private var dy = 0f
    private val step = object : Runnable {
        override fun run() {
            dx = rnd.nextInt(TILE).toFloat()
            dy = rnd.nextInt(TILE).toFloat()
            invalidate()
            if (running) postDelayed(this, FRAME_MS)
        }
    }

    init {
        // A million random numbers: not on the thread that is building Home.
        Thread {
            val tile = tile()
            post { paint.shader = BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT); invalidate() }
        }.start()
    }

    private fun tile(): Bitmap {
        val r = Random(7)
        val n = TILE * 2
        // Cubed: most values next to nothing, a few strong.
        val fine = FloatArray(n * n) { val u = r.nextFloat() * 2f - 1f; u * u * u }
        val w = floatArrayOf(1f, 3f, 3f, 1f)
        val px = IntArray(TILE * TILE)
        for (y in 0 until TILE) for (x in 0 until TILE) {
            // Four by four of the fine noise around this pixel, weighted to its middle: it shares its edge with its neighbours.
            var v = 0f
            for (j in 0 until 4) {
                val row = ((y * 2 - 1 + j + n) % n) * n
                for (i in 0 until 4) v += fine[row + (x * 2 - 1 + i + n) % n] * w[i] * w[j]
            }
            v /= 64f
            // Light and dark specks around transparent, so the picture's brightness is unchanged.
            val a = (Math.abs(v) * STRENGTH).toInt().coerceAtMost(PEAK)
            px[y * TILE + x] = if (v >= 0) Color.argb(a, 255, 255, 255) else Color.argb(a, 0, 0, 0)
        }
        return Bitmap.createBitmap(px, TILE, TILE, Bitmap.Config.ARGB_8888)
    }

    /** Home sets this as it comes to the front and leaves. */
    var running = false
        set(v) {
            if (field == v) return
            field = v
            removeCallbacks(step)
            if (v) post(step)
        }

    override fun onDraw(canvas: Canvas) {
        if (paint.shader == null) return
        canvas.translate(-dx, -dy)
        canvas.drawPaint(paint)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(step)
        super.onDetachedFromWindow()
    }

    private companion object {
        const val TILE = 512
        /** A speck's alpha (of 255) per unit of noise: about 4 on average, and never over [PEAK]. */
        const val STRENGTH = 44f
        const val PEAK = 24
        const val FRAME_MS = 42L
    }
}

/** Where [LiveBackground] and [GrainView] sit: straight over the wallpaper picture, under everything else. */
fun FrameLayout.addAmbience(live: LiveBackground, grain: GrainView, afterIndex: Int) {
    addView(live.view, afterIndex + 1, FrameLayout.LayoutParams(-1, -1))
    addView(live.standIn, afterIndex + 2, FrameLayout.LayoutParams(-1, -1))
    addView(grain, afterIndex + 3, FrameLayout.LayoutParams(-1, -1))
}

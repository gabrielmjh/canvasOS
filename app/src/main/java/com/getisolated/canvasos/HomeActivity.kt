package com.getisolated.canvasos

import android.app.Activity
import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.getisolated.canvasos.tv.Input
import com.getisolated.canvasos.tv.TvControls
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * tvOS style home: a low glass dock and a compact status row in the top-right.
 */
class HomeActivity : Activity(), TileAdapter.Listener {
    companion object {
        private const val EXTRA_GUARD = "com.getisolated.canvasos.GUARD"
        private const val EXTRA_WAKE = "com.getisolated.canvasos.WAKE"
        /** The Top Shelf: the space between two cards, and how dark (of 255) the wallpaper gets behind the row. */
        private const val SHELF_GAP_DP = 14
        private const val SHELF_SHADE = 96
        /** While a film plays behind Home, the name pill's glass ([Frost]) reads its colours this often, each reading fading in over the last. */
        private const val FROST_MS = 500L
        /** From the settings ("Personnaliser le Centre de contrôle"): the home opens with the Control Center in edit mode. */
        const val EXTRA_EDIT_CC = "com.getisolated.canvasos.EDIT_CC"
        /** From the phone page's « Ouvrir » ([PhoneServer]): open the grid entry [EXTRA_KEY] as OK on its tile would. */
        const val ACTION_OPEN = "com.getisolated.canvasos.OPEN"
        const val EXTRA_KEY = "com.getisolated.canvasos.KEY"
        private const val REQUEST_BLUETOOTH = 41

        /**
         * How the home guard and the boot receiver bring the home screen back: the same task, with
         * no HOME category. Where canvasOS is not the system home, that category made Android open a
         * second, home-type task with a fresh screen every time (Aerial, Xiaomi MiTV-MFTR0).
         */
        fun bringBack(ctx: Context): Intent = Intent(ctx, HomeActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            .putExtra(EXTRA_GUARD, true)
    }

    private lateinit var root: FrameLayout
    private lateinit var scene: FrameLayout
    private lateinit var backdrop: FrameLayout
    private val live by lazy { LiveBackground(this) }
    private val grain by lazy { GrainView(this) }
    private lateinit var bg: ImageView
    private lateinit var header: FrameLayout
    private lateinit var clockText: TextView
    /** The large clock top left, with the date above it ([Prefs.CLOCK_LARGE]). */
    private lateinit var bigClock: LinearLayout
    private lateinit var bigDate: TextView
    private lateinit var bigTime: TextView
    /** The weather ([Weather]): "14°" and its icon left of the corner clock, a line under the large clock's date. */
    private lateinit var wxCorner: LinearLayout
    private lateinit var wxIcon: ImageView
    private lateinit var wxTemp: TextView
    private lateinit var wxLine: TextView
    private var intro: Intro? = null
    private lateinit var avatar: IconButton
    private lateinit var netButton: IconButton
    private lateinit var ccButton: IconButton
    /** The small player top left ([Prefs.homePlayer]): cover, title and artist of what plays; OK opens its app. */
    private lateinit var homePlayer: HomePlayer
    /** Local addition: the weather as a card, top left, in one row with the small player ([Prefs.weatherCard]). */
    private lateinit var weatherCard: WeatherCard
    /** The lyrics layer of the scene, between the wallpaper and the dock (the Paroles button shows and hides it). */
    private lateinit var lyricsView: LyricsView
    private var lyricsOn = false
    /** How far the grid and the dock are pushed down while the lyrics show: a row, so the dock only peeks out. */
    private var lyricsShift = 0f
    private val lyricsTween = Tween()
    /** Remote shortcuts ([KeyMap], Réglages → Télécommande), read again whenever the home screen comes back. */
    private var keyBindings: List<KeyMap.Binding> = emptyList()
    /** The bound key held down, and whether its hold already acted (its release then does nothing). */
    private var pressedKey = -1
    private var pressedFired = false
    private lateinit var grid: RecyclerView
    private lateinit var adapter: TileAdapter
    private lateinit var repo: AppRepo
    private lateinit var prefs: Prefs
    private lateinit var control: ControlCenter
    private val tv by lazy { TvControls(this) }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val sheets = ArrayList<Sheet>()

    /** Six to a row, as tvOS has them now (five before): the dock holds six apps. */
    private val cols = 6
    private var tileW = 0
    private var tileH = 0
    /** Space between two tiles of a row. */
    private var gridGap = 0
    private var rowPitch = 0
    private var firstRowY = 0
    /** Where the focused row sits once the grid is expanded below the dock. */
    private var expandedRowY = 0

    private var focusedPos = 0
    private var firstFocus = true
    /** Grid scroll position; RecyclerView's own estimate is unreliable for grids. */
    private var scrollY = 0
    private var shownBackground: String? = null
    @Volatile private var refreshing = false
    /** The wallpaper the background shows, or is fading to. */
    private var bgShown: Bitmap? = null
    /** The background's fade, while one may be under way; [drawFinalScene] draws it at its end. */
    private var bgFade: FadeDrawable? = null
    private val bgTween = Tween()
    private var sw = 0
    private var sh = 0

    /** Liquid Glass slab behind the first row, the "dock". */
    private lateinit var dock: ImageView
    private val dockRect = Rect()
    private var dockRadius = 0f
    /** The glass baked over the home picture, kept for when the lyrics' shade goes away. */
    @Volatile private var homeDock: Bitmap? = null
    /** The glass the dock shows, or is fading to. */
    private var dockShown: Bitmap? = null
    private var dockFade: FadeDrawable? = null
    private val dockTween = Tween()

    /**
     * Local addition: the dock's glass over a film ([LiveSlab], the dock's foreground). The film's
     * picture behind the dock is copied and baked on [glass], [Prefs.glassFps] times a second, so
     * the slab shows what moves behind it and not the still wallpaper the film covers.
     */
    private lateinit var slab: LiveSlab
    private val slabRegion = Rect()
    private val slabGrab by lazy { Bitmap.createBitmap(slab.srcW, slab.srcH, Bitmap.Config.ARGB_8888) }
    private val glassThread = android.os.HandlerThread("glass").apply { start() }
    private val glass = Handler(glassThread.looper)
    @Volatile private var slabOn = false
    @Volatile private var slabMs = 66L
    private var slabFails = 0
    /** For the log (`adb logcat -s canvasOSGlass`): frames baked, and the time their copies and bakes took, since the last line. */
    private var slabFrames = 0
    private var slabCopyMs = 0L
    private var slabBakeMs = 0L
    private var slabSince = 0L
    /** Each start of the loop has a number of its own: one that was stopped and started again does not run twice. */
    @Volatile private var slabRun = 0

    private fun slabStep(run: Int) {
        if (!slabOn || run != slabRun) return
        val t0 = android.os.SystemClock.uptimeMillis()
        live.copy(slabRegion, slabGrab, glass) { ok ->
            if (!slabOn || run != slabRun) return@copy
            val t1 = android.os.SystemClock.uptimeMillis()
            if (ok) {
                slabFails = 0
                val b = slab.bake(slabGrab)
                main.post { if (slabOn) slab.show(b) }
                val t2 = android.os.SystemClock.uptimeMillis()
                slabFrames++; slabCopyMs += t1 - t0; slabBakeMs += t2 - t1
                if (t2 - slabSince > 10_000) {
                    if (slabSince > 0) android.util.Log.d("canvasOSGlass", "live dock: ${slabFrames * 1000f / (t2 - slabSince)} fps, copy ${slabCopyMs.toFloat() / slabFrames} ms, bake ${slabBakeMs.toFloat() / slabFrames} ms")
                    slabFrames = 0; slabCopyMs = 0; slabBakeMs = 0; slabSince = t2
                }
            } else if (++slabFails > 20) {
                // The film's picture cannot be read here: a slab of clear glass, which what is behind simply shows through.
                android.util.Log.w("canvasOSGlass", "live dock: the film cannot be copied, see-through glass instead")
                main.post { slab.seeThrough = true; slabSync() }
                return@copy
            }
            glass.postDelayed({ slabStep(run) }, (slabMs - (android.os.SystemClock.uptimeMillis() - t0)).coerceAtLeast(2))
        }
    }

    /** Starts and stops the dock's live glass with what is on screen: a film showing, Home in front, the dock in its place, no lyrics. */
    private fun slabSync() {
        val a = if (resumed && !lyricsOn) live.view.alpha else 0f
        slab.strength = a
        // Clear glass shows the film itself: the glass baked over the still wallpaper gives way to it.
        dock.imageAlpha = if (slab.seeThrough) ((1f - a) * 255).toInt() else 255
        val on = a > 0f && dock.alpha > 0f && !slab.seeThrough
        if (on == slabOn) return
        slabOn = on
        if (on) { val run = ++slabRun; slabSince = 0; glass.post { slabStep(run) } } else if (a == 0f) slab.clear()
    }

    /** The name pill's glass ([Frost]): the wash of the picture behind it ([FrostField]), worked out on [glass]. */
    private val frostGrab by lazy { Bitmap.createBitmap(FrostField.GRAB_W, FrostField.GRAB_H, Bitmap.Config.ARGB_8888) }
    private var frostBusy = false
    /** What the wash on screen was made from: the still picture, or [live] for a film's. */
    private var frostOf: Any? = null
    private var frostIdle = 0
    /** While a film plays, the wash follows its colours: read twice a second, off the main thread. Back to the still wallpaper's once no film shows. */
    private val frostInUse get() = NAME_PILL
    private val frostTick = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            if (!resumed || !frostInUse) return
            if (!live.showing) {
                // Not at once: between two films the picture is away for a second.
                if (++frostIdle >= 5) frostFromStill(1000)
            } else if (!frostBusy) {
                frostIdle = 0
                frostBusy = true
                glass.post {
                    live.copy(null, frostGrab, glass) { ok ->
                        val w = if (ok) FrostField.render(frostGrab) else null
                        main.post {
                            frostBusy = false
                            if (w != null && resumed && live.showing) { frostOf = live; FrostField.show(w, FROST_MS) }
                        }
                    }
                }
            }
            main.postDelayed(this, FROST_MS)
        }
    }

    /** The wash of the still wallpaper: worked out once per picture, fading in with it over [ms]. Not while a film shows. */
    private fun frostFromStill(ms: Long) {
        val pic = bgShown ?: return
        if (!frostInUse || live.showing || frostOf === pic) return
        glass.post {
            val w = FrostField.renderStill(pic)
            main.post { if (!isDestroyed && bgShown === pic && !live.showing) { frostOf = pic; FrostField.show(w, ms) } }
        }
    }

    /**
     * Top Shelf: what the focused dock app published, as a row of cards over the wallpaper, above
     * the dock (tvOS's Top Shelf). The wallpaper stays, only shaded a little behind the row.
     */
    private lateinit var shelf: FrameLayout
    /** The heading and the cards: what fades and slides when the focused app changes. */
    private lateinit var shelfRow: LinearLayout
    private lateinit var shelfHeading: TextView
    private lateinit var shelfCards: LinearLayout
    private val shelfTween = Tween()
    private val shelfRowTween = Tween()
    private val net = Executors.newFixedThreadPool(3)
    /** Finds what an app's shelf shows and waits for its pictures, one app at a time. */
    private val shelfLoader = Executors.newSingleThreadExecutor()
    private var shelfPkg: String? = null
    private var pendingShelf: String? = null
    /** The app whose content is being fetched for the shelf; an answer for any other app is dropped. */
    @Volatile private var shelfLoading: String? = null
    /** The cards the row shows: the same ones again (back from an app) are left as they are. */
    private var shelfItems: List<Shelf.Item> = emptyList()
    private var shelfShown = false
    /** Back from an app: what the row shows may be out of date, and is asked for again. */
    private var shelfStale = false
    private val shelfShow = Runnable { pendingShelf?.let { showShelf(it) } }
    /** How the shelf comes and goes (a ViewPropertyAnimator's default curve, as it had). */
    private val shelfCurve = android.view.animation.AccelerateDecelerateInterpolator()

    /** Position being dragged in "edit home screen" mode, or -1. */
    private var moving = -1

    /** The folder open over the grid ([FolderOverlay]), or null. */
    private var folderView: FolderOverlay? = null

    private val pkgReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val pkg = i.data?.schemeSpecificPart
            repo.invalidate(pkg)
            reload(pkg)
        }
    }

    /** A name, tile picture or the hidden list changed on the phone page ([AppRepo.notifyChanged]). */
    private val tileReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            // A profile's photo changed on the phone page: only the avatar is drawn again.
            if (i.hasExtra(Profiles.EXTRA_AVATAR)) { showAvatar(); return }
            val pkg = i.getStringExtra(AppRepo.EXTRA_PKG)
            // The profile was switched over adb (ConfigReceiver): that profile's home, as from the avatar.
            if (pkg == null && prefs.currentProfile != shownProfile) { showProfile(); return }
            repo.invalidate(pkg)
            reload(pkg)
        }
    }

    /**
     * Tile pictures pushed over adb show up on the next return home. Compared with what the grid
     * shows, not with the last scan: the phone page or settings may have scanned since.
     */
    private fun checkCustomTiles() {
        io.execute {
            AppRepo.scanCustomTiles(this)
            main.post { if (adapter.apps.any { e -> (e.folder ?: listOf(e)).any { it.tileStamp != AppRepo.tileStamp(it.pkg) } }) reload() }
        }
    }

    /**
     * Xiaomi shows its own screensaver (with ads) after system/screen_saver_timeout instead of
     * Android's, so the photo frame starts 15 s ahead of it when the home screen sits idle, and
     * keeps the screen on so Xiaomi's does not follow. Elsewhere Android's screensaver applies.
     */
    private val idleFrame = Runnable {
        if (hasWindowFocus() && sheets.isEmpty() && !control.isOpen) openFrame()
    }

    private fun firmwareSaverDelay(): Long? {
        // Local addition: the launcher's own idle time ([Prefs.saverIdleMin]) comes first.
        prefs.saverIdleMin.takeIf { it > 0 }?.let { return it * 60_000L }
        val t = runCatching { Settings.System.getLong(contentResolver, "screen_saver_timeout") }.getOrNull() ?: return null
        return if (t > 0) maxOf(30_000L, t - 15_000L) else null
    }

    private fun restartIdle() {
        main.removeCallbacks(idleFrame)
        firmwareSaverDelay()?.let { main.postDelayed(idleFrame, it) }
    }

    fun openFrame() {
        startActivity(Intent(this, FrameActivity::class.java))
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    private val ticker = object : Runnable {
        override fun run() {
            updateClock()
            applyBackground()
            updateWeather()
            main.postDelayed(this, 60_000 - System.currentTimeMillis() % 60_000 + 50)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action == ACTION_OPEN) pendingOpen = intent.getStringExtra(EXTRA_KEY)
        Tween.readScale(this)
        prefs = Prefs(this)
        repo = AppRepo(this)
        shownProfile = prefs.currentProfile
        buildViews()
        control = ControlCenter(this, root)
        // Covers the screen before its first frame, so the home screen is never seen ahead of it.
        if (Intro.dueAfterBoot(this)) playIntro()
        reload()
        registerReceiver(pkgReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        })
        registerReceiver(screenOn, IntentFilter(Intent.ACTION_SCREEN_ON))
        // Only this app sends it (setPackage); not exported where Android lets a receiver say so.
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(tileReceiver, IntentFilter(AppRepo.ACTION_TILE_CHANGED), RECEIVER_NOT_EXPORTED)
        else registerReceiver(tileReceiver, IntentFilter(AppRepo.ACTION_TILE_CHANGED))
        KeeperService.start(this)
        if (!prefs.adbAuthorized) main.postDelayed({ askAdbAuthorization() }, if (intro != null) 8000L else 1500L)
        // Started from the settings while no home screen was running.
        if (intent.getBooleanExtra(EXTRA_EDIT_CC, false)) main.postDelayed({ if (!isDestroyed) control.open(edit = true, first = true) }, 800)
    }

    // ------------------------------------------------------------------- intro

    /*
     * Waking from standby works like a boot: the home screen comes to the front, whatever was open,
     * and the intro plays. The broadcast can arrive before or after onResume, so both places check.
     */
    private var resumed = false
    private var wakeIntro = false
    private val screenOn = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (prefs.intro != Prefs.INTRO_WAKE) return
            if (resumed) { playIntro(wake = true); return }
            wakeIntro = true
            // The home app may start activities from the background.
            startActivity(Intent(c, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(EXTRA_WAKE, true))
        }
    }

    /** Plays the boot animation over the home screen; [preview] is the one started from settings. */
    fun playIntro(preview: Boolean = false, wake: Boolean = false) {
        if (intro != null) return
        if (!preview) prefs.introBoot = Intro.bootStamp(this)
        sheets.toList().forEach { it.dismiss() }
        control.close()
        closeFolder(animate = false)
        intro = Intro(this, root, scene, prefs.introSound) {
            intro = null
            if (sheets.isEmpty() && !control.isOpen) focusAt(focusedPos)
        }.also { it.start(if (wake) prefs.wakeDelay.toLong() else 0) }
    }

    override fun onDestroy() {
        unregisterReceiver(pkgReceiver)
        main.removeCallbacksAndMessages(null)
        homePlayer.shutdown()
        control.destroy()
        intro?.finish()
        runCatching { unregisterReceiver(screenOn) }
        runCatching { unregisterReceiver(tileReceiver) }
        io.shutdown()
        slabOn = false
        glassThread.quitSafely()
        net.shutdown()
        shelfLoader.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ layout

    private fun buildViews() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val match = { FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT) }
        scene = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        backdrop = FrameLayout(this)
        root.addView(scene, match())
        scene.addView(backdrop, match())
        bg = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        backdrop.addView(bg, match())
        // Local addition (Ambience.kt): a looping film over the still wallpaper, and film grain over both.
        backdrop.addAmbience(live, grain, backdrop.indexOfChild(bg))
        grain.visibility = if (prefs.grain) View.VISIBLE else View.GONE
        // The lyrics darken the wallpaper and stand under the dock, the grid and the header.
        lyricsView = LyricsView(this, io).apply {
            // No lyrics for this track (or LRCLIB out of reach): the button stays in, and the lyrics, if up, go.
            onAvailability = { ok ->
                homePlayer.lyricsAvailable = ok == true
                if (ok == false && lyricsOn) {
                    setLyricsShown(false)
                    Toast.makeText(this@HomeActivity, "No synced lyrics for this track", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val dm = resources.displayMetrics
        sw = dm.widthPixels
        sh = dm.heightPixels
        FrostField.screenW = sw
        FrostField.screenH = sh
        // Proportions measured from a 1920×1080 tvOS 26 screenshot, since brought to six columns.
        val side = (sw * 0.0583f).toInt()          // 112 px
        // The Top Shelf's gap: its six posters stand exactly over the dock's six tiles.
        val gap = dp(SHELF_GAP_DP)                 // 28 px
        gridGap = gap
        tileW = (sw - side * 2 - gap * (cols - 1)) / cols   // 259 px
        tileH = tileW * 9 / 16
        // A row and, under it, room for a focused tile's name ([TileCell.label]).
        rowPitch = tileH + dp(52)                  // 249 px
        // The dock sits at the bottom; only the top edge of the next row peeks out below it, clear of the name under a dock tile.
        firstRowY = (sh * 0.99f).toInt() - rowPitch   // 820 px
        expandedRowY = (sh * 0.36f).toInt()

        // The dock hugs the first row: a focused tile (scaled 1.12) nearly touches its edges.
        val pad = dp(15)
        dockRect.set(side - pad, firstRowY - pad, sw - side + pad, firstRowY + tileH + pad)
        dockRadius = dp(11) + pad.toFloat()
        buildShelf(side)
        scene.addView(lyricsView, match())
        dock = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_XY }
        // Over a film, the same glass baked from the film's own picture, frame after frame (slabSync).
        slab = LiveSlab(dockRect.width(), dockRect.height(), dockRadius)
        slabRegion.set(dockRect)
        slabRegion.inset(-slab.margin, -slab.margin)
        dock.foreground = slab
        glass.post { slab.prepare() }
        live.onAlpha = { slabSync() }
        live.onShown = { frostIdle = 0; frostTick.run() }
        scene.addView(dock, FrameLayout.LayoutParams(dockRect.width(), dockRect.height()).apply {
            leftMargin = dockRect.left; topMargin = dockRect.top
        })

        // A persistent status row, also visible over Top Shelf and the expanded app grid.
        header = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        // The tvOS 26 clock this launcher started with: the date over a large thin clock, top left.
        bigDate = text(20f, bold = true).apply { setShadowLayer(dp(8).toFloat(), 0f, 0f, Color.argb(60, 0, 0, 0)) }
        bigTime = TextView(this).apply {
            setTextColor(Color.WHITE)
            typeface = Fonts.inter(this@HomeActivity, 250)
            textSize = 118f
            includeFontPadding = false
            letterSpacing = -0.02f
            setShadowLayer(dp(12).toFloat(), 0f, 0f, Color.argb(50, 0, 0, 0))
        }
        bigClock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bigDate, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4) })
            addView(bigTime, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
        }
        header.addView(bigClock, FrameLayout.LayoutParams(-2, -2).apply {
            leftMargin = side - dp(4); topMargin = (sh * 0.197f).toInt()
        })
        clockText = text(14f, weight = 600).apply {
            setShadowLayer(dp(5).toFloat(), 0f, dp(1).toFloat(), Color.argb(140, 0, 0, 0))
        }
        val icons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            // The padding is the room a focused (enlarged) disc grows into; don't clip it away.
            clipToPadding = false
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        netButton = IconButton(this, R.drawable.ic_wifi) {
            runCatching { startActivity(tv.wifiIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
        ccButton = IconButton(this, R.drawable.ic_toggles) { control.open() }
        // A long press on OK opens it in edit mode, to move, resize, remove or add its controls.
        ccButton.setOnLongClickListener { control.open(edit = true); true }
        netButton.contentDescription = "Network Settings"
        ccButton.contentDescription = "Control Center"
        icons.addView(clockText, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(10) })
        buildWeather(icons)
        icons.addView(netButton, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(6) })
        icons.addView(ccButton, LinearLayout.LayoutParams(dp(28), dp(28)))
        avatar = IconButton(this, 0, portrait = true) { profileSheet() }.apply {
            id = View.generateViewId()
            contentDescription = "Profils"
        }
        showAvatar()
        icons.addView(avatar, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginStart = dp(6) })
        header.addView(icons, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.TOP).apply {
            rightMargin = dp(32); topMargin = dp(26)
        })
        listOf(netButton, ccButton, avatar).forEach { b ->
            b.setOnKeyListener { _, code, e ->
                if (e.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (code) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> { focusAt(focusedPos); true }
                    // Left from the first corner button reaches the small player, when it is up.
                    KeyEvent.KEYCODE_DPAD_LEFT -> if (b === netButton && homePlayer.shown) { homePlayer.focusCapsule(); true } else false
                    else -> false
                }
            }
        }
        netButton.nextFocusRightId = View.generateViewId().also { ccButton.id = it }
        ccButton.nextFocusLeftId = View.generateViewId().also { netButton.id = it }
        ccButton.nextFocusRightId = avatar.id
        avatar.nextFocusLeftId = ccButton.id
        // The small player, top left, its middle level with the corner buttons' (26 + 8 + 14 dp). Its
        // glass is baked over what the header stands on: the wallpaper.
        homePlayer = HomePlayer(this, io, SceneSource(scene) { listOf(header) }) { pkg -> openPlaying(pkg) }.apply {
            onLost = { focusAt(focusedPos) }
            onDown = { focusAt(focusedPos) }
            onRight = { netButton.requestFocus() }
            onLyrics = { toggleLyrics() }
            onReading = { n ->
                lyricsView.update(n)
                if (n == null && lyricsOn) setLyricsShown(false)
            }
        }
        // Local addition: the weather card first, the player after it, so that music starting moves nothing.
        weatherCard = WeatherCard(this)
        val topLeft = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            addView(weatherCard, LinearLayout.LayoutParams(-2, dp(WeatherCard.HEIGHT_DP)).apply { marginEnd = dp(10) })
            addView(homePlayer, LinearLayout.LayoutParams(-2, dp(HomePlayer.HEIGHT_DP)))
        }
        header.addView(topLeft, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply {
            topMargin = dp(26)
        })
        scene.addView(header, match())

        adapter = TileAdapter(repo, tileW, tileH, this).apply { setHasStableIds(true); dockCount = cols }
        grid = RecyclerView(this).apply {
            clipChildren = false
            clipToPadding = false
            itemAnimator?.changeDuration = 0
            // Room below the last row so it can scroll up to the expanded position.
            setPadding(side, firstRowY, side, sh - expandedRowY - tileH)
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            overScrollMode = View.OVER_SCROLL_NEVER
            setItemViewCacheSize(30)
        }
        grid.layoutManager = object : GridLayoutManager(this, cols) {
            override fun requestChildRectangleOnScreen(
                parent: RecyclerView, child: View, rect: Rect, immediate: Boolean, focusedChildVisible: Boolean,
            ): Boolean {
                // The dock row rests at the bottom; any other row is brought up to the expanded position.
                val row = getPosition(child) / cols
                val wantedOffset = if (row == 0) 0 else firstRowY + row * rowPitch - expandedRowY
                val dy = wantedOffset - scrollY
                if (dy != 0) parent.smoothScrollBy(0, dy, Motion.ease, 360)
                return true
            }
        }
        grid.adapter = adapter
        // Tiles update in place; the default cross-fade would swap in a second view and drop focus.
        (grid.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        grid.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(out: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                val col = parent.getChildAdapterPosition(view) % cols
                out.left = col * gap / cols
                out.right = gap - (col + 1) * gap / cols
                out.bottom = rowPitch - tileH
            }
        })
        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, state: Int) {
                // Rows that came up under the header show through the small player's glass once they stop.
                if (state == RecyclerView.SCROLL_STATE_IDLE) homePlayer.refreshGlass()
            }

            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                // Measured from the rows themselves: layouts and jumps (reloads, scrollToPosition)
                // move the grid with dy = 0, so a running sum of dy drifts away from the truth.
                scrollY = gridOffset() ?: (scrollY + dy)
                val off = scrollY.toFloat()
                // The glass was baked for its resting place, so it fades out quickly once it moves.
                dock.translationY = -off + lyricsShift
                dock.alpha = (1f - off / (rowPitch * 0.7f)).coerceIn(0f, 1f)
                slabSync()
                // The large clock gives way to the rows coming up under it.
                if (!shelfShown) bigClock.alpha = dock.alpha
            }
        })
        scene.addView(grid, match())
        header.bringToFront()
        // While the lyrics show, where focus goes decides how much of them shows (lyricsLayout).
        root.viewTreeObserver.addOnGlobalFocusChangeListener { _, _ -> if (lyricsOn) lyricsLayout() }
        setContentView(root)
    }

    /**
     * Shows the gradient theme, or the photo for the current rotation slot (cross-fading when it
     * changes). Called every minute; the next photo is downloaded only when its turn comes.
     */
    private fun applyBackground() {
        val theme = prefs.background
        if (!Wallpapers.isPhoto(theme)) return showBackground(theme, null)
        if (refreshing) return
        refreshing = true
        io.execute {
            val walls = Wallpapers(this, Wallpapers.sourceFor(theme))
            runCatching { walls.refresh(); walls.advance(prefs.wallMinutes) }
            val photo = walls.current()
            refreshing = false
            main.post { if (!isDestroyed && prefs.background == theme) showBackground(theme, photo) }
        }
    }

    /**
     * The Control Center's "Photo suivante": moves the photo source on now (downloading the next
     * picture if the day's list still has one) and shows it; a gradient theme has nothing to move.
     */
    fun nextWallpaper(report: (String) -> Unit) {
        val theme = prefs.background
        if (!Wallpapers.isPhoto(theme)) { report("Wallpaper: fixed gradient, choose a photo source"); return }
        if (refreshing) return
        refreshing = true
        report("Next Photo…")
        io.execute {
            val walls = Wallpapers(this, Wallpapers.sourceFor(theme))
            val changed = runCatching { walls.refresh(); walls.advance(prefs.wallMinutes, force = true) }.getOrDefault(false)
            val photo = walls.current()
            refreshing = false
            main.post {
                if (isDestroyed) return@post
                if (prefs.background == theme) showBackground(theme, photo)
                report(if (changed) "" else if (photo == null) "No photos yet" else "Only one photo available right now")
            }
        }
    }

    private fun showBackground(theme: String, photo: java.io.File?) {
        val key = if (Wallpapers.isPhoto(theme)) "$theme:${photo?.name}" else theme
        if (key == shownBackground) return
        shownBackground = key
        io.execute {
            val bmp = photo?.let { Wallpapers(this, Wallpapers.sourceFor(theme)).forHome(it) } ?: Backgrounds.render(if (Wallpapers.isPhoto(theme)) "green" else theme)
            // Baked before anything moves: the dock's glass changes with the picture, not after it.
            val glass = bakeDock(bmp)
            homeDock = glass
            main.post {
                if (isDestroyed) return@post
                // Under the lyrics the dock shows their shade: that glass takes over once the picture has settled.
                if (lyricsOn) main.postDelayed({ if (!isDestroyed) restageDock(300) }, 1250)
                // The first picture rises from black; the next ones cross-fade over 1.2 s.
                val first = bgShown == null
                val ms = if (first) 300L else 1200L
                val curve = if (first) android.view.animation.AccelerateDecelerateInterpolator() else android.view.animation.LinearInterpolator()
                val pic = FadeDrawable(bgShown, bmp).also { bg.setImageDrawable(it) }
                bgFade = pic
                bgShown = bmp
                homePlayer.refreshGlass()
                // The name pill's glass takes the new picture's colours as it fades in.
                frostFromStill(ms)
                val glassFade = stageDock(glass)
                control.backgroundChanging(ms) { drawFinalScene(it) }
                // The small player's glass fades to the new picture in step with it.
                homePlayer.glassFollow(ms, curve) { drawFinalScene(it) }
                runFade(bgTween, pic, ms, curve)
                runFade(dockTween, glassFade, ms, curve)
            }
        }
    }

    /** The dock's glass over [picture] (shown centre-cropped, full screen); blocking, off the main thread. */
    private fun bakeDock(picture: Bitmap): Bitmap =
        LiquidGlass.bake(picture, sw, sh, dockRect, dockRadius).also { it.prepareToDraw() }

    /** The dock's glass while the lyrics show: over the picture under their shade, and a row lower when the dock is pushed down ([shifted]). */
    private val lyricsDocks = HashMap<String, Bitmap>()
    private fun bakeLyricsDock(picture: Bitmap, shifted: Boolean): Bitmap {
        val key = "${System.identityHashCode(picture)}|$shifted"
        synchronized(lyricsDocks) { lyricsDocks[key] }?.let { return it }
        val rect = Rect(dockRect).apply { if (shifted) offset(0, rowPitch) }
        // The glass is baked bright whatever lies under it, so the shade goes over the slab itself: the
        // dock then reads as standing under the lyrics' veil, like the picture around it.
        val alpha = if (shifted) LyricsView.SHADE_ALPHA else (LyricsView.SHADE_ALPHA * 0.35f).toInt()
        // The bake comes out immutable: shaded on a mutable copy.
        val g = LiquidGlass.bake(picture, sw, sh, rect, dockRadius).copy(Bitmap.Config.ARGB_8888, true).also {
            Canvas(it).drawColor(Color.argb(alpha, 0, 0, 0), android.graphics.PorterDuff.Mode.SRC_ATOP)
            it.prepareToDraw()
        }
        synchronized(lyricsDocks) { lyricsDocks.clear(); lyricsDocks[key] = g }
        return g
    }

    /** The dock's glass for the state at hand: bright at rest, shaded (and shifted) under the lyrics; faded in over [ms]. */
    private fun restageDock(ms: Long) {
        val pic = bgShown ?: return
        val on = lyricsOn
        val shifted = on && lyricsShiftTarget > 0f
        io.execute {
            val g = runCatching { if (on) bakeLyricsDock(pic, shifted) else homeDock ?: bakeDock(pic) }
                .onFailure { android.util.Log.w("canvasOSLyrics", "dock glass bake failed", it) }.getOrNull() ?: return@execute
            main.post {
                val why = when {
                    isDestroyed -> "destroyed"; bgShown !== pic -> "picture changed"; lyricsOn != on -> "lyrics toggled meanwhile"
                    on && (lyricsShiftTarget > 0f) != shifted -> "shift changed"; dockShown === g -> "same glass"; else -> null
                }
                android.util.Log.d("canvasOSLyrics", "dock glass on=$on shifted=$shifted -> ${why ?: "staged"}")
                if (why != null) return@post
                runFade(dockTween, stageDock(g), ms, Motion.ease)
            }
        }
    }
    private var lyricsShiftTarget = 0f

    /**
     * Puts [glass] in the dock over the glass it shows, not drawn yet: nothing changes until
     * [runFade] starts it, in the same frame and on the same curve as the picture it refracts.
     */
    private fun stageDock(glass: Bitmap): FadeDrawable =
        FadeDrawable(dockShown, glass).also { dock.setImageDrawable(it); dockFade = it; dockShown = glass }

    private fun runFade(t: Tween, f: FadeDrawable, ms: Long, curve: android.animation.TimeInterpolator) =
        t.start(ms, curve, end = { f.from = null }) { f.progress = it }

    /**
     * Draws the home scene into [canvas] as [prepare] leaves it, then undoes it with [restore]:
     * one call on the UI thread, so no frame on screen ever shows the change.
     */
    private fun drawScene(canvas: Canvas, prepare: () -> Unit, restore: () -> Unit) {
        prepare()
        try { scene.draw(canvas) } finally { restore() }
    }

    /**
     * The home scene as the transitions under way will leave it: the background and the dock at
     * the end of their fades, the shelf's row settled in place, or gone. The Control
     * Center's glass takes it as its target ([ControlCenter.backgroundChanging]), so it changes
     * with the background instead of after it. Read when called: a later transition's end wins.
     */
    private fun drawFinalScene(canvas: Canvas) {
        val undo = ArrayList<() -> Unit>()
        fun alpha(v: View, a: Float) { val o = v.alpha; if (o != a) { v.alpha = a; undo += { v.alpha = o } } }
        drawScene(canvas, prepare = {
            // Settled without an invalidate: the views on screen are not redrawn for this.
            listOfNotNull(bgFade, dockFade).forEach { f -> if (!f.settled) { f.settled = true; undo += { f.settled = false } } }
            if (shelfShown) {
                alpha(shelf, 1f)
                alpha(bigClock, 0f)
                alpha(shelfRow, 1f)
                val ty = shelfRow.translationY
                if (ty != 0f) { shelfRow.translationY = 0f; undo += { shelfRow.translationY = ty } }
            } else {
                alpha(shelf, 0f)
                alpha(bigClock, dock.alpha)
            }
        }, restore = { undo.asReversed().forEach { it() } })
    }

    // ------------------------------------------------------------------- shelf

    private fun buildShelf(side: Int) {
        shelf = FrameLayout(this).apply { alpha = 0f; visibility = View.INVISIBLE; clipChildren = false }
        // A soft shade from under the status row down: the captions stay readable over a bright photo.
        shelf.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.TRANSPARENT, Color.argb(SHELF_SHADE, 0, 0, 0), Color.argb(SHELF_SHADE, 0, 0, 0)))
        }, FrameLayout.LayoutParams(-1, (sh * 0.86f).toInt(), Gravity.BOTTOM))
        shelfHeading = text(16f, Color.argb(235, 255, 255, 255), weight = 600).apply {
            maxLines = 1
            setShadowLayer(dp(8).toFloat(), 0f, dp(1).toFloat(), Color.argb(150, 0, 0, 0))
        }
        shelfCards = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            // The cards' shadows fall outside them.
            clipChildren = false
            clipToPadding = false
        }
        shelfRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            addView(shelfHeading, LinearLayout.LayoutParams(-1, -2))
            addView(shelfCards, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        }
        // As wide as the dock's row of tiles and starting where it does; the captions end clear of the dock.
        shelf.addView(shelfRow, FrameLayout.LayoutParams(sw - side * 2, -2, Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = side; bottomMargin = sh - dockRect.top + dp(20)
        })
        backdrop.addView(shelf, FrameLayout.LayoutParams(-1, -1))
    }

    /** How many cards of [shape] the row holds, and their size in px: the row is exactly as wide as the dock's tiles. */
    private fun shelfCardSize(shape: Int): Triple<Int, Int, Int> {
        val n = if (shape == Shelf.WIDE) 5 else 6
        val w = (shelfRow.layoutParams.width - dp(SHELF_GAP_DP) * (n - 1)) / n
        return Triple(n, w, when (shape) { Shelf.TALL -> w * 3 / 2; Shelf.SQUARE -> w; else -> w * 9 / 16 })
    }

    /** One card: the picture with the app tiles' corners and a soft shadow, how far the user got along its bottom, two lines under it. */
    private fun shelfCard(item: Shelf.Item, pic: Bitmap, w: Int, h: Int): View {
        val card = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(32, 32, 36))
            clipRounded(dp(11).toFloat())
            elevation = dp(8).toFloat()
            addView(ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setImageBitmap(pic) }, FrameLayout.LayoutParams(-1, -1))
        }
        if (item.progress > 0f) {
            // The bar reads on any picture: a little shade under it.
            card.addView(View(this).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.TRANSPARENT, Color.argb(150, 0, 0, 0)))
            }, FrameLayout.LayoutParams(-1, dp(30), Gravity.BOTTOM))
            val track = w - dp(16)
            val bar = FrameLayout(this).apply {
                background = rounded(Color.argb(90, 255, 255, 255), dp(2).toFloat())
                addView(View(context).apply { background = rounded(Color.WHITE, dp(2).toFloat()) },
                    FrameLayout.LayoutParams((track * item.progress).toInt().coerceAtLeast(dp(4)), -1))
            }
            card.addView(bar, FrameLayout.LayoutParams(track, dp(3), Gravity.BOTTOM or Gravity.START).apply { leftMargin = dp(8); bottomMargin = dp(8) })
        }
        // A hairline of light around the card: a dark poster keeps its edge on a dark picture.
        card.addView(View(this).apply {
            background = GradientDrawable().apply { cornerRadius = dp(11).toFloat(); setStroke(dp(1), Color.argb(34, 255, 255, 255)) }
        }, FrameLayout.LayoutParams(-1, -1))
        fun line(t: TextView, s: String) = t.apply {
            text = s
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(dp(6).toFloat(), 0f, dp(1).toFloat(), Color.argb(160, 0, 0, 0))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            addView(card, LinearLayout.LayoutParams(w, h))
            addView(line(text(15f, weight = 600), item.title), LinearLayout.LayoutParams(w, -2).apply { topMargin = dp(10) })
            addView(line(text(13f, Color.argb(190, 255, 255, 255), weight = 500), item.meta), LinearLayout.LayoutParams(w, -2).apply { topMargin = dp(4) })
        }
    }

    private fun showShelf(pkg: String) {
        pendingShelf = null
        shelfStale = false
        shelfLoading = pkg
        shelfLoader.execute {
            // Focus moved on while an earlier app's pictures were loading.
            if (shelfLoading != pkg) return@execute
            // Watch Next, a preview channel, TMDB or the web, whichever has something (Shelf.load).
            val content = Shelf.load(this, pkg)
            val items = content?.items.orEmpty()
            // One shape for the whole row: the one most of its pictures have.
            val shape = items.groupingBy { it.shape }.eachCount().maxByOrNull { it.value }?.key ?: Shelf.WIDE
            val (n, w, h) = shelfCardSize(shape)
            // Every picture before anything shows: the row comes up whole, not card by card. A
            // picture that is missing or too small gives its place to the next item.
            val cards = runCatching {
                items.take(n + 3).map { it to net.submit(java.util.concurrent.Callable { Shelf.card(this, it.image, w, h) }) }
                    .mapNotNull { (item, pic) -> pic.get()?.let { item to it } }
                    .take(n)
            }.getOrDefault(emptyList())
            main.post {
                if (shelfLoading != pkg || control.isOpen || isDestroyed) return@post
                shelfLoading = null
                if (content == null || cards.isEmpty()) {
                    // The focused app has nothing to show: the previous app's shelf fades out now.
                    if (adapter.apps.getOrNull(focusedPos)?.pkg == pkg) hideShelf()
                    return@post
                }
                shelfPkg = pkg
                fillShelf(content.source, cards, w, h)
            }
        }
    }

    /**
     * Puts [cards] in the row under [heading]. A shelf that is down comes up with them; one that is
     * up for another app fades its row out, then the new one in, the shade staying where it is.
     */
    private fun fillShelf(heading: String, cards: List<Pair<Shelf.Item, Bitmap>>, w: Int, h: Int) {
        val items = cards.map { it.first }
        if (shelfShown && items == shelfItems && shelfHeading.text.toString() == heading) return
        val fill = {
            shelfItems = items
            shelfHeading.text = heading
            shelfCards.removeAllViews()
            cards.forEachIndexed { k, (item, pic) ->
                shelfCards.addView(shelfCard(item, pic, w, h), LinearLayout.LayoutParams(w, -2).apply { if (k > 0) leftMargin = dp(SHELF_GAP_DP) })
            }
            // The Control Center's glass, if it opens now, is blurred from the scene with this row.
            control.backgroundChanging(0) { drawFinalScene(it) }
        }
        val rise = {
            shelfRowTween.start(380, Motion.ease) { p ->
                shelfRow.alpha = p
                shelfRow.translationY = lerp(dp(12).toFloat(), 0f, p)
            }
        }
        if (!shelfShown) {
            shelfRow.alpha = 0f
            fill()
            setShelfVisible(true)
            rise()
        } else {
            val a0 = shelfRow.alpha
            shelfRowTween.start(150, Motion.ease, end = { fill(); rise() }) { p -> shelfRow.alpha = lerp(a0, 0f, p) }
        }
    }

    private fun setShelfVisible(v: Boolean) {
        if (v == shelfShown) return
        shelfShown = v
        if (v) shelf.visibility = View.VISIBLE
        // The large clock gives way to the shelf.
        bigClock.animate().alpha(if (v) 0f else dock.alpha).setDuration(350).start()
        val ms = if (v) 380L else 260L
        control.backgroundChanging(ms) { drawFinalScene(it) }
        val a0 = shelf.alpha
        val a1 = if (v) 1f else 0f
        val y0 = shelfRow.translationY
        shelfTween.start(ms, shelfCurve, end = {
            if (!shelfShown) {
                shelf.visibility = View.INVISIBLE
                shelfCards.removeAllViews()
                shelfItems = emptyList()
            }
        }) {
            shelf.alpha = lerp(a0, a1, it)
            // Going, the row sinks a little towards the dock.
            if (!v) shelfRow.translationY = lerp(y0, dp(10).toFloat(), it)
        }
    }

    private fun hideShelf() {
        main.removeCallbacks(shelfShow)
        shelfRowTween.cancel()
        pendingShelf = null
        shelfLoading = null
        shelfPkg = null
        setShelfVisible(false)
    }

    /** The Control Center opens: a shelf about to load waits for the dock to be focused again. */
    fun holdShelf() {
        main.removeCallbacks(shelfShow)
    }

    private fun updateClock() {
        val now = Date()
        clockText.text = SimpleDateFormat(if (prefs.clock24) "HH:mm" else "h:mm a", Locale.US).format(now)
        bigDate.text = SimpleDateFormat("EEEE d MMMM", Locale.US).format(now).replaceFirstChar { it.titlecase(Locale.US) }
        // The large clock leaves out AM/PM, as tvOS did; at that size it reads as the time of day.
        bigTime.text = SimpleDateFormat(if (prefs.clock24) "HH:mm" else "h:mm", Locale.US).format(now)
    }

    private fun applyClockStyle() {
        val style = prefs.clockStyle
        clockText.visibility = if (style == Prefs.CLOCK_CORNER) View.VISIBLE else View.GONE
        bigClock.visibility = if (style == Prefs.CLOCK_LARGE) View.VISIBLE else View.GONE
        updateClock()
    }

    /** The weather views, next to the clocks they go with; hidden until there is a forecast to show. */
    private fun buildWeather(icons: LinearLayout) {
        wxIcon = ImageView(this)
        wxTemp = text(14f, weight = 600).apply {
            setShadowLayer(dp(5).toFloat(), 0f, dp(1).toFloat(), Color.argb(140, 0, 0, 0))
        }
        wxCorner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            addView(wxIcon, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(4) })
            addView(wxTemp)
        }
        icons.addView(wxCorner, icons.indexOfChild(clockText), LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(12) })
        wxLine = text(18f, Color.argb(230, 255, 255, 255), weight = 500).apply {
            setShadowLayer(dp(8).toFloat(), 0f, 0f, Color.argb(60, 0, 0, 0))
            visibility = View.GONE
        }
        bigClock.addView(wxLine, bigClock.indexOfChild(bigDate) + 1, LinearLayout.LayoutParams(-2, -2).apply {
            marginStart = dp(4); topMargin = dp(6)
        })
    }

    /**
     * Shows the kept forecast with the clock style in use, and has a new one fetched when it is due
     * ([Weather.refreshIfDue]). From [ticker]: once a minute while the home screen is in front.
     */
    private fun updateWeather() {
        // Offline, the weather goes rather than showing a forecast that can no longer be refreshed.
        val f = if (prefs.weather && Net.isConnected(this)) Weather.cached(this) else null
        val style = prefs.clockStyle
        // The card says it all: the small reading beside the clock steps aside for it.
        val card = prefs.weatherCard && style == Prefs.CLOCK_CORNER
        weatherCard.bind(prefs.weatherPlace, if (card) f else null)
        wxCorner.visibility = if (f != null && style == Prefs.CLOCK_CORNER && !card) View.VISIBLE else View.GONE
        wxLine.visibility = if (f != null && style == Prefs.CLOCK_LARGE) View.VISIBLE else View.GONE
        if (f != null) {
            val icon = Weather.icon(f)
            if (wxIcon.tag != icon) { wxIcon.setImageResource(icon); wxIcon.tag = icon }
            Weather.degrees(f.temp).let { if (wxTemp.text.toString() != it) wxTemp.text = it }
            Weather.now(f).let { if (wxLine.text.toString() != it) wxLine.text = it }
        }
        Weather.refreshIfDue(this) { main.post { if (resumed && !isDestroyed) updateWeather() } }
    }

    /** The home scene alone, without the control center or any dialog; the glass controls sample it. */
    val sceneView: View get() = scene

    private fun updateNetworkIcon() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val caps = try { cm.getNetworkCapabilities(cm.activeNetwork) } catch (e: SecurityException) { null }
        val wired = caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        netButton.setIcon(if (wired) R.drawable.ic_ethernet else R.drawable.ic_wifi)
        netButton.alpha = if (caps == null) 0.4f else 1f
    }

    /** Pins a TV input to the grid, or takes it off (out of its folder too, so it does not come back there). */
    fun pinInput(i: Input, on: Boolean) {
        val enc = InputTile.encode(i)
        prefs.pinnedInputs = prefs.pinnedInputs.filter { InputTile.decode(it)?.uri != i.uri }.toSet() + if (on) setOf(enc) else emptySet()
        if (on) prefs.hidden = prefs.hidden - InputTile.key(i)
        else prefs.editFolders { Folders.remove(it, InputTile.key(i)) }
        reload()
    }

    fun isPinned(i: Input) = prefs.pinnedInputs.any { InputTile.decode(it)?.uri == i.uri }

    /** Shows the grid again from the saved state; [first] puts focus on its first entry (another profile's grid). */
    private fun reload(changed: String? = null, first: Boolean = false) {
        io.execute {
            val list = repo.orderedVisible()
            main.post {
                val focusedPkg = adapter.apps.getOrNull(focusedPos)?.pkg
                adapter.submit(list, changed)
                pendingOpen?.let { pendingOpen = null; openFromPhone(it) }
                val idx = if (first) 0 else list.indexOfFirst { it.pkg == focusedPkg }.coerceAtLeast(0)
                // An open folder follows the grid; one that was deleted or emptied closes.
                folderView?.let { fv ->
                    val f = list.firstOrNull { it.pkg == fv.key }
                    if (f == null || f.folder.isNullOrEmpty()) closeFolder()
                    else fv.update(f, changed, focus = sheets.isEmpty() && !control.isOpen)
                }
                grid.post {
                    // On first show the header buttons grab default focus; the grid should have it.
                    val headerOk = header.hasFocus() && !firstFocus && !first
                    // A new profile's grid: focus goes to its first entry even if the old grid had it (stable ids would keep it on the same app).
                    if ((first || !grid.hasFocus()) && !headerOk && sheets.isEmpty() && !control.isOpen && folderView == null) focusAt(idx)
                    firstFocus = false
                    // A new list can leave the grid between rows; put the focused row back where it belongs.
                    grid.post { grid.focusedChild?.let { grid.layoutManager?.requestChildRectangleOnScreen(grid, it, Rect(), false, true) } }
                }
            }
        }
    }

    /** How far the grid is scrolled from its resting place, worked out from the first laid-out tile. */
    private fun gridOffset(): Int? {
        val lm = grid.layoutManager ?: return null
        val child = grid.getChildAt(0) ?: return null
        val p = grid.getChildAdapterPosition(child).takeIf { it >= 0 } ?: return null
        return firstRowY + (p / cols) * rowPitch - lm.getDecoratedTop(child)
    }

    private fun focusAt(pos: Int) {
        if (adapter.itemCount == 0) return
        val p = pos.coerceIn(0, adapter.itemCount - 1)
        val vh = grid.findViewHolderForAdapterPosition(p)
        if (vh != null) vh.itemView.requestFocus() else {
            grid.scrollToPosition(p)
            grid.post { grid.findViewHolderForAdapterPosition(p)?.itemView?.requestFocus() }
        }
    }

    // ------------------------------------------------------------------- tiles

    override fun onTileFocused(pos: Int, cell: TileCell) {
        focusedPos = pos
        shelfFor(pos)
    }

    /** The Top Shelf of the dock tile at [pos], or none; nothing while the lyrics show (they take the whole picture). */
    private fun shelfFor(pos: Int) {
        val app = adapter.apps.getOrNull(pos)
        val pkg = app?.pkg
        main.removeCallbacks(shelfShow)
        // Shelf.has is cheap; what there is to show is found off the main thread (showShelf). Inputs and folders have none.
        if (!lyricsOn && pos < cols && pkg != null && app.input == null && app.folder == null && pkg != packageName && moving < 0 && Shelf.has(this, pkg)) {
            if (pkg != shelfPkg || !shelfShown || shelfStale) {
                // The shelf of the previous app stays up while the next one loads: when it arrives the
                // rows change places; when there is nothing, the shelf fades out then (showShelf).
                pendingShelf = pkg
                shelfLoading = null
                // Wait for focus to settle so sliding along the dock does not flicker.
                main.postDelayed(shelfShow, 300)
            }
        } else hideShelf()
    }

    override fun onTileClicked(pos: Int, cell: TileCell) {
        if (moving >= 0) { endMove(); return }
        val app = adapter.apps.getOrNull(pos) ?: return
        if (app.folder != null) { openFolder(pos); return }
        launch(app, cell, app.pkg)
    }

    /**
     * Opens [app] from its tile, or switches to it for a TV input. [recent] is what "Récents" brings
     * to the front once it has opened: the app itself, or the folder it was opened from. Without a
     * [cell] (opened from the phone) the app opens without zooming out of a tile.
     */
    private fun launch(app: AppEntry, cell: TileCell?, recent: String) {
        app.input?.let { i -> io.execute { tv.setInput(i) }; return }
        // The stock launcher (Xiaomi's PatchWall) can only be opened through the system Home action.
        if (HomeGuardService.isStockHome(app.pkg) && HomeGuardService.openStockLauncher()) {
            rememberOpened(recent)
            return
        }
        val intent = repo.launchIntent(app) ?: return
        val opts = cell?.let { ActivityOptions.makeScaleUpAnimation(it.card, 0, 0, it.card.width, it.card.height) }
        try {
            startActivity(intent, opts?.toBundle())
            rememberOpened(recent)
        } catch (e: Exception) {
            Toast.makeText(this, "Can't open ${app.label}", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Only successful app launches reorder the shelf; editing or failed launches never do, and
     * neither does a launch while the dock is "Fixe" (Prefs.dockRecents off): the arrangement the
     * user made with "Modifier l'accueil" stays as it is.
     */
    private fun rememberOpened(pkg: String) {
        if (!prefs.dockRecents) return
        val visible = adapter.apps.map { it.pkg }
        prefs.order = RecentOrder.promote(pkg, visible, prefs.order)
        reload()
    }

    override fun onTileLongPressed(pos: Int, cell: TileCell) {
        if (moving >= 0) return
        val app = adapter.apps.getOrNull(pos) ?: return
        if (app.folder != null) { folderMenu(app, pos); return }
        app.input?.let { i ->
            val s = Sheet(root).title(app.label).message(null)
                .button("Edit Home") { startMove(pos) }
                .button("Rename") { rename(app, pos) }
            // An input opens from a folder like from the grid.
            folderButtons(s, app, pos)
            showSheet(s.button("Unpin from Home") { pinInput(i, false) }
                .button("Cancel") {}, restoreFocusTo = pos)
            return
        }
        val s = Sheet(root).title(app.label).message(null)
            .button("Edit Home") { startMove(pos) }
            .button("Rename") { rename(app, pos) }
        folderButtons(s, app, pos)
        // A restricted profile neither hides apps nor reaches what is shared with every profile (pictures, system screens).
        val kid = prefs.restricted
        // A picture of the user's, from the phone page or pushed over adb (AppRepo.customTileFile).
        if (app.tileStamp != 0L && !kid) s.button("Original Artwork") {
            repo.invalidate(app.pkg)
            io.execute {
                AppRepo.clearCustomTile(this, app.pkg)
                main.post { reload(app.pkg) }
            }
        }
        if (!kid) s.button("Hide") {
            prefs.hidden = prefs.hidden + app.pkg
            reload()
        }
        if (repo.isOwn(app.pkg)) {
            showSheet(s.button("Cancel") {}, restoreFocusTo = pos)
            return
        }
        if (!kid) s.button("App Info") { appInfo(app) }
        if (!repo.isEssential(app.pkg)) s.button("Delete App") { unlocked("Delete App") { confirmDelete(app, pos) } }
        s.button("Cancel") {}
        showSheet(s, restoreFocusTo = pos)
    }

    private fun appInfo(app: AppEntry) {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.pkg}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // ----------------------------------------------------------------- folders

    /** "Nouveau dossier…" and, once there are folders, "Ajouter au dossier…", for the entry at [pos] of the grid. */
    private fun folderButtons(s: Sheet, app: AppEntry, pos: Int) {
        s.button("New Folder…") { newFolder(app, pos) }
        if (adapter.apps.any { it.folder != null }) s.button("Add to Folder…") { pickFolder(app, pos) }
    }

    /** A folder named on the TV's keyboard ("Dossier" when left empty), in [app]'s place on the grid, with [app] in it. */
    private fun newFolder(app: AppEntry, pos: Int) {
        showSheet(Sheet(root).title("New Folder").message("The folder takes ${app.label}'s place on Home, with the app inside.")
            .input("", Folders.DEFAULT_NAME) { name ->
                val id = Folders.newId(prefs.folderList().map { it.id })
                prefs.editFolders { Folders.create(it, id, name, listOf(app.pkg)) }
                prefs.order = Folders.orderReplacing(adapter.apps.map { it.pkg }, prefs.order, app.pkg, listOf(Folders.key(id)))
                reload()
            }, restoreFocusTo = pos)
    }

    private fun pickFolder(app: AppEntry, pos: Int) {
        val s = Sheet(root).title("Add to Folder").message("${app.label} leaves Home for the folder you choose.")
        for (f in adapter.apps.filter { it.folder != null }) s.button(f.label) {
            Folders.idOf(f.pkg)?.let { id -> prefs.editFolders { Folders.add(it, id, app.pkg) } }
            reload()
        }
        showSheet(s.button("Cancel") {}, restoreFocusTo = pos)
    }

    private fun folderMenu(f: AppEntry, pos: Int) {
        showSheet(Sheet(root).title(f.label).message(null)
            .button("Open") { openFolder(pos) }
            .button("Edit Home") { startMove(pos) }
            .button("Rename Folder") { renameFolder(f, pos) }
            .button("Add Apps…") { pickApps(f) }
            .button("Delete Folder") { confirmDeleteFolder(f, pos) }
            .button("Cancel") {}, restoreFocusTo = pos)
    }

    private fun renameFolder(f: AppEntry, pos: Int) {
        showSheet(Sheet(root).title("Rename Folder").message(null)
            .input(f.label, Folders.DEFAULT_NAME) { name ->
                Folders.idOf(f.pkg)?.let { id -> prefs.editFolders { Folders.rename(it, id, name) } }
                reload()
            }, restoreFocusTo = pos)
    }

    /**
     * Ticks apps into and out of folder [f]: its own apps first (ticked), then the grid's. Each press
     * shows at once behind the sheet; an app ticked off goes back to the end of the grid.
     */
    private fun pickApps(f: AppEntry) {
        val id = Folders.idOf(f.pkg) ?: return
        val s = Sheet(root).title("Add Apps").message("Checked apps are in ${f.label}; the rest stay on Home.")
        for (a in f.folder.orEmpty()) s.toggle(a.label, true) { on -> setInFolder(id, a.pkg, on) }
        for (a in adapter.apps.filter { it.folder == null }) s.toggle(a.label, false) { on -> setInFolder(id, a.pkg, on) }
        // Apps that leave the grid can shift the folder: focus finds it by key.
        showSheet(s.button("OK") {}, restoreKey = f.pkg)
    }

    private fun setInFolder(id: String, pkg: String, on: Boolean) {
        if (!on) return removeFromFolder(pkg)
        prefs.editFolders { Folders.add(it, id, pkg) }
        reload()
    }

    /** Takes [pkg] out of its folder, back onto the grid at its end. */
    private fun removeFromFolder(pkg: String) {
        prefs.editFolders { Folders.remove(it, pkg) }
        prefs.order = Folders.orderAtEnd(adapter.apps.map { it.pkg }, prefs.order, pkg)
        reload()
    }

    private fun confirmDeleteFolder(f: AppEntry, pos: Int) {
        showSheet(Sheet(root).title("Delete “${f.label}”?").message("The folder goes away; its apps return to Home in its place.")
            .button("Delete") {
                val id = Folders.idOf(f.pkg) ?: return@button
                // Every app it held, hidden ones included, so they keep a place in the order.
                val apps = prefs.folderList().firstOrNull { it.id == id }?.apps.orEmpty()
                prefs.editFolders { Folders.delete(it, id) }
                prefs.order = Folders.orderReplacing(adapter.apps.map { it.pkg }, prefs.order, f.pkg, apps)
                reload()
            }
            .button("Cancel") {}, restoreFocusTo = pos)
    }

    /** Opens the folder at [pos] over the grid; an empty one goes straight to picking its apps. */
    private fun openFolder(pos: Int) {
        val f = adapter.apps.getOrNull(pos) ?: return
        if (f.folder.isNullOrEmpty()) { pickApps(f); return }
        folderView?.close(animate = false)
        hideShelf()
        setGridBlocked(true)
        folderView = FolderOverlay(root, repo, f, tileW, tileH, gridGap, rowPitch, cols, adapter.tvosFocus, folderActions)
            .also { it.open() }
    }

    /** Closes the open folder and focuses its tile again, wherever the grid now has it. */
    private fun closeFolder(animate: Boolean = true) {
        val fv = folderView ?: return
        folderView = null
        fv.close(animate)
        adapter.apps.indexOfFirst { it.pkg == fv.key }.takeIf { it >= 0 }?.let { focusedPos = it }
        // A sheet still closing (one opened from the folder) restores the grid itself when it is gone.
        if (sheets.isEmpty() && !control.isOpen) restoreGridFocus()
    }

    private val folderActions = object : FolderOverlay.Actions {
        override fun onLaunch(app: AppEntry, cell: TileCell) {
            // "Récents" brings the folder forward, not the app inside it.
            folderView?.let { launch(app, cell, it.key) }
        }

        override fun onMenu(app: AppEntry, pos: Int) {
            val s = Sheet(root).title(app.label).message(null)
                .button("Remove from Folder") { removeFromFolder(app.pkg) }
                .button("Renommer") { rename(app, null) }
            if (!repo.isOwn(app.pkg) && !prefs.restricted) s.button("App Info") { appInfo(app) }
            showSheet(s.button("Cancel") {})
        }
    }

    /** Names the tile; an empty name gives the app back its own. The TV's keyboard does the typing. */
    private fun rename(app: AppEntry, pos: Int?) {
        showSheet(Sheet(root).title("Rename “${app.label}”").message("Leave the field empty to go back to the original name, “${app.originalLabel}”.")
            .input(app.label, app.originalLabel) { text ->
                val name = text.trim()
                prefs.setLabel(app.pkg, name.takeIf { it.isNotEmpty() && it != app.originalLabel })
                reload(app.pkg)
            }, restoreFocusTo = pos)
    }

    /**
     * Deletes through local adb, which also removes preinstalled apps the system
     * won't let go of ("pm uninstall --user 0": the APK stays on the system
     * partition, so it can be restored from settings).
     */
    private fun confirmDelete(app: AppEntry, pos: Int) {
        val system = repo.isSystem(app.pkg)
        if (!prefs.adbAuthorized) {
            if (!system) {
                startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${app.pkg}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            }
            showSheet(Sheet(root).title("Allow Local Debugging")
                .message("Deleting a preinstalled app needs local debugging. Press Start: the TV shows “Allow debugging?”. Check “Always allow”, then choose “Allow”.")
                .button("Start") { authorizeAdb() }
                .button("Cancel") {}, restoreFocusTo = pos)
            return
        }
        val msg = when {
            system -> "This app is preinstalled on the TV. Once deleted, it no longer appears on Home and no longer runs in the background. You can restore it in Home Settings → Apps → Removed Preinstalled Apps."
            repo.isLauncher(app.pkg) -> "This app is a home screen, which can take over if this one has a problem. Without it, the TV will have no backup home if this one fails to start. The app and its data will be deleted."
            else -> "The app and its data will be deleted."
        }
        showSheet(Sheet(root).title("Delete “${app.label}”?").message(msg)
            .button("Delete") {
                io.execute {
                    val out = LocalAdb.shell(this, if (system) "pm uninstall -k --user 0 ${app.pkg}" else "pm uninstall ${app.pkg}", 15_000)
                    val ok = out?.contains("Success") == true
                    main.post {
                        if (ok) {
                            if (system) prefs.removed = prefs.removed + app.pkg
                            reload()
                        } else Toast.makeText(this, "Delete failed: ${out?.trim()?.take(80) ?: "local debugging unavailable"}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .button("Cancel") {}, restoreFocusTo = pos)
    }

    override fun onTileKey(pos: Int, cell: TileCell, keyCode: Int): Boolean {
        val (dx, dy) = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> -1 to 0
            KeyEvent.KEYCODE_DPAD_RIGHT -> 1 to 0
            KeyEvent.KEYCODE_DPAD_UP -> 0 to -1
            KeyEvent.KEYCODE_DPAD_DOWN -> 0 to 1
            else -> return false
        }
        adapter.lastDx = dx
        adapter.lastDy = dy
        val n = adapter.itemCount
        val col = pos % cols
        val target = pos + dx + dy * cols
        val lastRow = (n - 1) / cols
        val atEdge = (dx < 0 && col == 0) || (dx > 0 && (col == cols - 1 || pos == n - 1)) ||
            (dy < 0 && pos < cols) || (dy > 0 && pos / cols == lastRow)

        if (moving >= 0) {
            if (!atEdge) {
                val to = target.coerceIn(0, n - 1)
                adapter.move(pos, to)
                moving = to
                grid.post { focusAt(to) }
            } else Motion.bump(cell.card, dx, dy)
            return true
        }
        if (dy < 0 && pos < cols) {
            // Up from the first row reaches the corner buttons, or the small player from the two left columns while it is up.
            if (col < 2 && homePlayer.shown) homePlayer.focusCapsule() else ccButton.requestFocus()
            return true
        }
        if (atEdge) {
            Motion.bump(cell.card, dx, dy)
            return true
        }
        if (dy > 0 && target >= n) {
            // Partial last row: drop to its last tile like tvOS does.
            focusAt(n - 1)
            return true
        }
        return false
    }

    private fun startMove(pos: Int) {
        moving = pos
        adapter.movingPkg = adapter.apps[pos].pkg
        adapter.notifyItemChanged(pos)
        grid.post { focusAt(pos) }
        Toast.makeText(this, "Move with the arrows, then press OK", Toast.LENGTH_SHORT).show()
    }

    private fun endMove() {
        val pos = moving
        moving = -1
        adapter.movingPkg = null
        adapter.notifyItemChanged(pos)
        prefs.order = adapter.apps.map { it.pkg }
        grid.post { focusAt(pos) }
    }

    // ---------------------------------------------------------------- profiles

    private val pins by lazy { PinSheets(root, prefs) { showSheet(it) } }

    /** [action] at once, or after the PIN when the profile on screen is a restricted one. */
    private fun unlocked(title: String, action: () -> Unit) {
        if (prefs.restricted) pins.ask(title, ok = action) else action()
    }

    /**
     * The avatar shows the profile on screen: its photo, or its initial on its colour ([ProfileAvatar]).
     * It stays up whenever there is more than one profile, being the only way to switch from here,
     * even with "Photo de profil" off.
     */
    private fun showAvatar() {
        val p = prefs.current()
        avatar.setIcon(ProfileAvatar.drawable(this, p, IconButton.PORTRAIT_DP))
        avatar.contentDescription = "Profile: ${Profiles.displayName(p)}"
        avatar.visibility = if (prefs.showAvatar || prefs.profileList().size > 1) View.VISIBLE else View.GONE
    }

    /** The avatar's sheet: one button per profile (the current one ticked), then managing them in the settings. */
    private fun profileSheet() {
        val list = prefs.profileList()
        val current = prefs.currentProfile
        val unprotected = !prefs.hasPin && list.any { it.restricted }
        val msg = when {
            unprotected -> "A child profile asks for a PIN to switch profiles, open settings or delete an app. No PIN is set yet."
            list.size == 1 -> "Each profile has its own Home: app order, hidden apps, folders and wallpaper. Create one in “Manage Profiles…”."
            else -> null
        }
        val s = Sheet(root).title("Profiles").message(msg)
        for (p in list) {
            val name = Profiles.displayName(p)
            s.button(if (p.id == current) "✓  $name" else name, ProfileAvatar.drawable(this, p, PillButton.PICTURE_DP)) { if (p.id != current) switchTo(p) }
        }
        if (unprotected) s.button("Set a PIN…") { pins.choose("PIN") }
        // The settings ask for the PIN themselves in a restricted profile, however they are opened.
        s.button("Manage Profiles…") { openSettings(SettingsActivity.PAGE_PROFILES) }
        showSheet(s.button("Cancel") {})
    }

    /**
     * Switches to [p]: leaving a restricted profile takes the PIN, and a restricted profile cannot be
     * entered before there is one (it could be left freely, and the parent may not know).
     */
    private fun switchTo(p: Profile) {
        when {
            p.restricted && !prefs.hasPin -> pins.choose("PIN",
                "“${Profiles.displayName(p)}” is a child profile: first choose the PIN that will let you leave it (${Profiles.PIN_MIN} to ${Profiles.PIN_MAX} digits).") {
                applyProfile(p.id)
            }
            prefs.restricted -> pins.ask("Switch Profile") { applyProfile(p.id) }
            else -> applyProfile(p.id)
        }
    }

    /** Switches to profile [id], PIN already taken care of. */
    private fun applyProfile(id: String) {
        // A move in progress belongs to the grid being left.
        if (moving >= 0) endMove()
        if (prefs.switchProfile(id)) showProfile()
    }

    /** The profile whose home is on screen, to notice a switch made elsewhere (over adb). */
    private var shownProfile = Profiles.MAIN

    /** Shows the current profile's home: its grid from the first entry, its background and its avatar. */
    private fun showProfile() {
        shownProfile = prefs.currentProfile
        // A move left half done (a switch over adb) is dropped, not saved into the new profile's order.
        if (moving >= 0) { moving = -1; adapter.movingPkg = null }
        control.close()
        closeFolder(animate = false)
        hideShelf()
        repo.invalidate()
        focusedPos = 0
        showAvatar()
        applyBackground()
        reload(first = true)
    }

    /** Back from the settings' "Personnaliser le Centre de contrôle": the panel in edit mode, on its first control. */
    private fun editControlCenter() {
        sheets.toList().forEach { it.dismiss() }
        closeFolder(animate = false)
        if (moving >= 0) endMove()
        control.close()
        // Once the home screen is in front again and laid out.
        main.postDelayed({ if (!isDestroyed) control.open(edit = true, first = true) }, 350)
    }

    /** Opens the settings, on one of its pages ([SettingsActivity.EXTRA_PAGE]) or the main one. */
    fun openSettings(page: String? = null) {
        startActivity(Intent(this, SettingsActivity::class.java).apply { page?.let { putExtra(SettingsActivity.EXTRA_PAGE, it) } })
    }

    // ------------------------------------------------------------ overlays / keys

    /** Shows [s]; once it closes, focus goes back to the grid entry keyed [restoreKey], else at [restoreFocusTo]. */
    fun showSheet(s: Sheet, restoreFocusTo: Int? = null, restoreKey: String? = null): Sheet {
        sheets += s
        setGridBlocked(true)
        folderView?.block()
        s.onDismiss {
            sheets -= s
            val fv = folderView
            when {
                sheets.isNotEmpty() -> {}
                control.isOpen -> control.refocus()
                // A sheet opened from an open folder gives focus back to it; the grid stays blocked.
                fv != null -> fv.refocus()
                else -> {
                    setGridBlocked(false)
                    val at = restoreKey?.let { k -> adapter.apps.indexOfFirst { it.pkg == k }.takeIf { it >= 0 } }
                    focusAt(at ?: restoreFocusTo ?: focusedPos)
                }
            }
        }
        return s.show()
    }

    /** The top row (clock, weather, network, Control Center and profile buttons) steps aside while the Control Center is open. */
    fun setHeaderShown(shown: Boolean, immediate: Boolean = false) {
        // Back from the Control Center: the small player catches up at once rather than at its next reading.
        if (shown && resumed) homePlayer.poll()
        header.animate().cancel()
        if (immediate) { header.alpha = if (shown) 1f else 0f; return }
        header.animate().alpha(if (shown) 1f else 0f).setDuration(if (shown) 220 else 150).start()
    }

    /** Keeps D-pad focus from wandering from an overlay onto the screen behind it. */
    fun setGridBlocked(blocked: Boolean) {
        val mode = if (blocked) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
        grid.descendantFocusability = mode
        header.descendantFocusability = mode
    }

    fun restoreGridFocus() {
        folderView?.let { it.refocus(); return }
        setGridBlocked(false)
        focusAt(focusedPos)
    }

    /** The up of an injected long OK handled in [dispatchKeyEvent] is still to come and must not click. */
    private var dropOkUp = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        restartIdle()
        // Any key skips the intro to its closing zoom; nothing behind it reacts meanwhile.
        intro?.let { if (event.action == KeyEvent.ACTION_UP) it.skip(); return true }
        val code = event.keyCode
        if (shortcutKey(event)) return true
        if (event.action == KeyEvent.ACTION_UP && (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_MENU)) {
            when {
                sheets.isNotEmpty() -> sheets.last().dismiss()
                // Before the Control Center: Back from an open folder returns to the grid.
                folderView != null -> closeFolder()
                // The large player first: its cursor, then itself, before the panel closes.
                control.isOpen -> control.back()
                moving >= 0 -> endMove()
                header.hasFocus() -> focusAt(focusedPos)
                else -> control.open()
            }
            return true
        }
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_MENU) return true
        // A long OK injected by `input keyevent --longpress` (the phone page's trackpad, held still).
        // On Android 9 and 10, `input` sends the down, the long-press repeat and the up at the same
        // instant, so a view's own long-press timer never fires and it would see a plain click. A
        // repeat flagged as a long press at the very time of its down cannot come from a remote
        // (its repeats arrive after the long-press timeout): the focused view gets the long click
        // directly, its pending click is cancelled, and the up that follows is dropped. Views
        // without a long-click listener (the player times its own holds) are left alone.
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
            if (event.action == KeyEvent.ACTION_UP && dropOkUp) { dropOkUp = false; return true }
            val v = currentFocus
            if (event.action == KeyEvent.ACTION_DOWN && event.isLongPress && v != null && v.isLongClickable &&
                event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout() / 2
            ) {
                super.dispatchKeyEvent(KeyEvent.changeFlags(KeyEvent.changeAction(event, KeyEvent.ACTION_UP), event.flags or KeyEvent.FLAG_CANCELED))
                dropOkUp = true
                v.performLongClick()
                return true
            }
        }
        // The Control Center's grid: edit mode takes the arrows and OK first; otherwise a control
        // keeps the keys it uses (the slider's Left and Right) and the panel moves focus with the rest.
        if (control.isOpen && sheets.isEmpty() && folderView == null) {
            if (control.preKey(event)) return true
            if (super.dispatchKeyEvent(event)) return true
            return control.navKey(event)
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------------------------------------------------------------- remote shortcuts

    /**
     * A key bound in Réglages → Télécommande ([keyBindings]): its press acts on release, its
     * hold on the first repeat Android flags as a long press (the release then does nothing). A
     * key with a bound press is the shortcut's alone; one with only a bound hold keeps its press
     * (Back held opens the lyrics, Back pressed still goes back). Not while typing in a field.
     */
    private fun shortcutKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (keyBindings.isEmpty() || !KeyMap.uses(keyBindings, code) || currentFocus is android.widget.EditText) return false
        val press = KeyMap.find(keyBindings, code, false)
        val hold = KeyMap.find(keyBindings, code, true)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) { pressedKey = code; pressedFired = false }
                if (hold != null && event.isLongPress && pressedKey == code && !pressedFired) {
                    pressedFired = true
                    runShortcut(hold.action)
                    return true
                }
                return press != null || pressedFired
            }
            KeyEvent.ACTION_UP -> {
                val fired = pressedFired && pressedKey == code
                pressedKey = -1
                pressedFired = false
                if (fired) return true
                if (press != null) { runShortcut(press.action); return true }
            }
        }
        return false
    }

    /** Runs a shortcut's action: whatever is open on the home screen gives way first (the same action again closes it). */
    private fun runShortcut(action: String) {
        val ccWasOpen = control.isOpen
        sheets.toList().forEach { it.dismiss() }
        if (folderView != null) closeFolder(animate = false)
        if (moving >= 0) endMove()
        if (ccWasOpen) control.close()
        when {
            action == KeyMap.CONTROL_CENTER -> if (!ccWasOpen) main.post { control.open() }
            action == KeyMap.LYRICS -> toggleLyrics()
            action == KeyMap.PLAY_PAUSE -> withPlaying { n -> io.execute { n.playPause() }; refreshPlayerSoon() }
            action == KeyMap.NEXT -> withPlaying { n -> io.execute { n.next() }; refreshPlayerSoon() }
            action == KeyMap.PREVIOUS -> withPlaying { n ->
                io.execute { if (NowPlaying.restartsOnBack(n.positionNow())) n.seekTo(0L) else n.previous() }
                refreshPlayerSoon()
            }
            action == KeyMap.OPEN_PLAYING -> withPlaying { openPlaying(it.pkg) }
            action == KeyMap.NEXT_PHOTO -> nextWallpaper { msg -> if (msg.isNotEmpty()) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
            action == KeyMap.PHOTO_FRAME -> openFrame()
            action == KeyMap.SLEEP_TIMER -> control.sleepTimer()
            action == KeyMap.CLEAN -> control.cleanMemory()
            action == KeyMap.HOME_SETTINGS -> openSettings()
            action == KeyMap.TV_SETTINGS -> unlocked("TV Settings") {
                runCatching { startActivity(tv.settingsIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            action == KeyMap.PROFILES -> profileSheet()
            action.startsWith(KeyMap.APP) -> openPlaying(action.removePrefix(KeyMap.APP))
            action.startsWith(KeyMap.INPUT) -> InputTile.decode(action.removePrefix(KeyMap.INPUT))?.let { i -> io.execute { tv.setInput(i) } }
        }
    }

    /** [block] with the session that plays (the small player's reading, or a fresh one when it is off); a toast when there is none. */
    private fun withPlaying(block: (NowPlaying) -> Unit) {
        homePlayer.now?.let { block(it); return }
        io.execute {
            val reader = NowPlaying.Reader(this, 1, 1)
            val n = runCatching { reader.read() }.getOrNull()
            reader.shutdown()
            main.post {
                if (isDestroyed) return@post
                if (n != null) block(n) else Toast.makeText(this, "Nothing Playing", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** The small player reads the session again once the app has had time to act on a press. */
    private fun refreshPlayerSoon() = main.postDelayed({ if (resumed) homePlayer.poll() }, 600)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(Intro.EXTRA_PREVIEW, false)) { playIntro(preview = true); return }
        if (intent.getBooleanExtra(EXTRA_WAKE, false)) return  // onResume plays the intro
        if (intent.getBooleanExtra(EXTRA_EDIT_CC, false)) { editControlCenter(); return }
        if (intent.action == ACTION_OPEN) { openFromPhone(intent.getStringExtra(EXTRA_KEY).orEmpty()); return }
        checkCustomTiles()
        // Home pressed while already home: close everything and go back to the top.
        sheets.toList().forEach { it.dismiss() }
        control.close()
        if (moving >= 0) endMove()
        // The guard brought the screen back (an app exited to the stock launcher): stay where we were, in a folder too.
        if (intent.getBooleanExtra(EXTRA_GUARD, false)) return
        closeFolder(animate = false)
        focusedPos = 0
        // Scroll by our own offset: smoothScrollToPosition aligns to the padding and leaves the grid off its resting place.
        grid.smoothScrollBy(0, -scrollY, Motion.ease, 360)
        grid.postDelayed({ focusAt(0) }, 400)
    }

    /**
     * The phone page's « Ouvrir »: what OK on the tile does, over whatever the home screen had open.
     * An app in a folder counts as opened from its folder for "Récents", as on the TV.
     */
    /** An « Ouvrir » that started the activity itself: served once the grid is loaded ([reload]). */
    private var pendingOpen: String? = null

    private fun openFromPhone(key: String) {
        sheets.toList().forEach { it.dismiss() }
        control.close()
        if (moving >= 0) endMove()
        val pos = adapter.apps.indexOfFirst { it.pkg == key }
        val entry = adapter.apps.getOrNull(pos)
        when {
            entry?.folder != null -> openFolder(pos)
            entry != null -> launch(entry, null, entry.pkg)
            else -> adapter.apps.firstOrNull { f -> f.folder?.any { it.pkg == key } == true }?.let { f ->
                launch(f.folder!!.first { it.pkg == key }, null, f.pkg)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        Guard.ensure(this)
        main.postDelayed({ Guard.rebindIfStalled(this) }, 5_000)
    }

    override fun onResume() {
        super.onResume()
        Foreground.resumed(this)
        // Renamed or recoloured in the settings meanwhile, or switched over adb.
        if (prefs.currentProfile != shownProfile) showProfile() else showAvatar()
        adapter.tvosFocus = prefs.focusTvos(this)
        applyClockStyle()
        control.applyStyle()
        if (wakeIntro) { wakeIntro = false; playIntro(wake = true) }
        // What was just watched changes the apps' Watch Next rows.
        Shelf.onHomeResumed()
        resumed = true
        prefs.homeInFront = true
        HomeGuardService.onHomeResumed()
        restartIdle()
        applyBackground()
        grain.visibility = if (prefs.grain) View.VISIBLE else View.GONE
        grain.running = prefs.grain
        live.speed = prefs.liveSpeed
        if (prefs.liveWall) live.start() else live.stop()
        // The glass over a film: how often the dock's is baked, and the film's colours in the name pill's.
        slabMs = 1000L / prefs.glassFps
        slab.seeThrough = false
        slabFails = 0
        Frost.tint = prefs.frostTint
        frostIdle = 0
        main.postDelayed(frostTick, FROST_MS)
        updateNetworkIcon()
        checkCustomTiles()
        main.removeCallbacks(ticker)
        ticker.run()
        control.refresh()
        // What was just watched may have changed the row: asked again, and left alone if it is the same.
        shelfStale = shelfShown
        if (shelfShown && !control.isOpen) shelfPkg?.let { pendingShelf = it; main.postDelayed(shelfShow, 300) }
        homePlayer.lyricsEnabled = prefs.lyrics
        lyricsView.lookup = prefs.lyrics && prefs.nowPlaying && prefs.homePlayer
        lyricsView.align = prefs.lyricsAlign
        homePlayer.start(prefs.nowPlaying && prefs.homePlayer)
        keyBindings = KeyMap.parse(prefs.keyMap)
        // The TV's own keys, caught by the accessibility service when the user asked for it (KeyCapture).
        KeyCapture.home = { e -> shortcutKey(e) }
        // Notification banners (Prefs.banners) show in here while the home screen is in front.
        Banners.attach(root)
    }

    override fun onPause() {
        // Leaving for another app (or standby) ends the intro rather than leaving it half played.
        intro?.finish()
        live.stop()
        main.removeCallbacks(frostTick)
        grain.running = false
        resumed = false
        slabSync()
        prefs.homeInFront = false
        main.removeCallbacks(idleFrame)
        main.removeCallbacks(ticker)
        main.removeCallbacks(shelfShow)
        KeyCapture.home = null
        if (lyricsOn) setLyricsShown(false, animate = false)
        homePlayer.stop()
        Banners.detach(root)
        Foreground.paused(this)
        super.onPause()
    }

    /** The Paroles button (and its shortcut): the lyrics show, or go away again. */
    private fun toggleLyrics() {
        if (!lyricsOn && (homePlayer.now == null || !lyricsView.available)) return
        setLyricsShown(!lyricsOn)
    }

    /**
     * The lyrics layer on or off: it fades over the darkened wallpaper, the grid and the dock
     * slide down a row so the dock only peeks out at the bottom (as the second row does), and
     * the Paroles button stays out, pressed. Everything stays navigable ([lyricsLayout]).
     */
    private fun setLyricsShown(on: Boolean, animate: Boolean = true) {
        if (lyricsOn == on) return
        lyricsOn = on
        homePlayer.lyricsOn = on
        if (on) { lyricsView.show(); lyricsView.update(homePlayer.now) } else lyricsView.hide()
        // The Top Shelf gives way to the lyrics, and comes back for the focused tile once they go.
        if (on) hideShelf() else shelfFor(focusedPos)
        // Under the lyrics the dock keeps the shaded glass baked over the still wallpaper, as it always had.
        slabSync()
        lyricsLayout(animate)
    }

    /**
     * With the lyrics on: focus up in the header (the capsule, the button) keeps
     * the grid down and the lyrics bright; focus down in the grid brings the grid back up and
     * leaves the lyrics faint behind it. Off: everything back in place.
     */
    private fun lyricsLayout(animate: Boolean = true) {
        val up = lyricsOn && (homePlayer.hasHeaderFocus || header.hasFocus())
        val target = if (up) rowPitch.toFloat() else 0f
        val shade = if (!lyricsOn) 0f else if (up) 1f else 0.35f
        if (lyricsOn) lyricsView.dim(shade)
        // The small player's glass fades with the lyrics' shade, drawn here at its end value.
        homePlayer.glassFollow(if (animate) 300 else 0, Motion.ease) { c ->
            val a = lyricsView.alpha
            val vis = lyricsView.visibility
            lyricsView.alpha = shade
            lyricsView.visibility = if (shade > 0f) View.VISIBLE else View.INVISIBLE
            try { drawFinalScene(c) } finally { lyricsView.alpha = a; lyricsView.visibility = vis }
        }
        // The dock's glass follows the shade over the picture (and its own place).
        lyricsShiftTarget = target
        restageDock(if (animate) 350 else 0)
        val from = lyricsShift
        fun apply(v: Float) {
            lyricsShift = v
            grid.translationY = v
            dock.translationY = -scrollY + v
        }
        lyricsTween.cancel()
        if (!animate || from == target) { apply(target); return }
        lyricsTween.start(350, Motion.ease, end = { control.refreshGlass() }) { f -> apply(lerp(from, target, f)) }
    }

    /**
     * OK on the small player: the app whose session plays opens, as its tile would (its recent
     * place in the dock included); one without a tile on this home opens as the Control Center's
     * large player does.
     */
    private fun openPlaying(pkg: String) {
        val app = adapter.apps.firstOrNull { it.pkg == pkg && it.input == null && it.folder == null }
            ?: adapter.apps.firstNotNullOfOrNull { f -> f.folder?.firstOrNull { it.pkg == pkg } }
        if (app != null) { launch(app, null, pkg); return }
        val pm = packageManager
        val intent = runCatching { pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg) }.getOrNull() ?: return
        runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private fun askAdbAuthorization() {
        if (prefs.adbAuthorized || prefs.debugPromptDismissed || isFinishing) return
        showSheet(Sheet(root).title("Enable Power Off and Memory")
            .message("Local debugging must be allowed once. Press Start: the TV shows “Allow debugging?”. Check “Always allow”, then choose “Allow”.")
            .button("Start") { authorizeAdb() }
            .button("Later") { prefs.debugPromptDismissed = true })
    }

    fun authorizeAdb() {
        Toast.makeText(this, "In the window that appears, check “Always allow”, then choose “Allow”", Toast.LENGTH_LONG).show()
        io.execute {
            val ok = LocalAdb.shell(this, "echo ok", 60_000) != null
            main.post {
                Toast.makeText(this, if (ok) "Done: power off and freeing memory are now available" else "Permission denied; try again in Home Settings", Toast.LENGTH_LONG).show()
                control.refresh()
            }
        }
    }

    /** The Bluetooth capsule's first press, from Android 12 on, where BLUETOOTH_CONNECT is asked on screen; before, the manifest grants it. */
    fun requestBluetoothPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 31) requestPermissions(arrayOf(Bluetooth.PERMISSION), REQUEST_BLUETOOTH)
        else control.onBluetoothPermission(true)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_BLUETOOTH) {
            control.onBluetoothPermission(grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED)
        }
    }
}

/**
 * [to] fading in over [from] as [progress] goes from 0 to 1, each centre-cropped to the bounds.
 * Drawn over rather than cross-faded: two opaque pictures never dip darker half-way, and a
 * picture fading in over another (the shelf) blends the same way, so the dock's glass, the
 * picture it refracts and the Control Center's glass stay identical on every frame.
 */
class FadeDrawable(var from: Bitmap?, private val to: Bitmap) : Drawable() {
    var progress = 0f
        set(v) { field = v; invalidateSelf() }
    /** Draws the end of the fade, without invalidating: for a scene drawn off screen. */
    var settled = false
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val m = android.graphics.Matrix()
    /** The whole drawable's alpha ([ImageView.setImageAlpha]): the dock's still glass gives way to clear glass over a film. */
    private var all = 255

    override fun draw(c: Canvas) {
        val p = if (settled) 1f else progress
        val f = from
        if (p < 1f && f != null) cover(c, f, 255)
        if (p > 0f) cover(c, to, (p * 255).toInt().coerceIn(0, 255))
    }

    private fun cover(c: Canvas, b: Bitmap, alpha: Int) {
        val r = bounds
        val s = maxOf(r.width() / b.width.toFloat(), r.height() / b.height.toFloat())
        m.setScale(s, s)
        m.postTranslate(r.left + (r.width() - b.width * s) / 2, r.top + (r.height() - b.height * s) / 2)
        paint.alpha = alpha * all / 255
        c.drawBitmap(b, m, paint)
    }

    override fun setAlpha(alpha: Int) { if (all != alpha) { all = alpha; invalidateSelf() } }
    override fun setColorFilter(cf: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Round glyph button for the top-right corner; fills white when focused. */
class IconButton(ctx: Context, icon: Int, private val portrait: Boolean = false, onClick: () -> Unit) : FrameLayout(ctx) {
    /** [icon] 0: none yet, for a [portrait] set later with [setIcon]. */
    private val img = ImageView(ctx).apply {
        if (icon != 0) setImageResource(icon)
        if (portrait) {
            scaleType = ImageView.ScaleType.CENTER_CROP
            // A full circle whatever is set: a photo's square corners never show.
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) = outline.setOval(0, 0, view.width, view.height)
            }
            clipToOutline = true
        }
    }
    private val disc = android.graphics.drawable.GradientDrawable().apply {
        shape = android.graphics.drawable.GradientDrawable.OVAL
        setColor(Color.TRANSPARENT)
    }

    init {
        isFocusable = true
        isClickable = true
        background = disc
        val size = ctx.dp(if (portrait) PORTRAIT_DP else 16)
        addView(img, LayoutParams(size, size, Gravity.CENTER))
        setOnClickListener { onClick() }
        setOnFocusChangeListener { _, f ->
            disc.setColor(if (f) Color.WHITE else Color.TRANSPARENT)
            if (!portrait) img.setColorFilter(if (f) Color.BLACK else Color.WHITE)
            tweenScale(if (f) 1.1f else 1f, 150)
        }
    }

    fun setIcon(res: Int) = img.setImageResource(res)
    fun setIcon(d: Drawable) = img.setImageDrawable(d)

    companion object {
        /** Side of a portrait (the profile's avatar), in dp; a glyph is 16. */
        const val PORTRAIT_DP = 24
    }
}

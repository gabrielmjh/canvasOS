package com.getisolated.canvasos

import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.tv.TvContract
import android.net.Uri
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Top Shelf content for the focused dock app. An app's items come from the first of these that has
 * something:
 * 1. its Android TV Watch Next programs ("Continuer à regarder", [Prefs.watchNext]), which Netflix,
 *    YouTube, Prime Video and most Western apps publish to TvProvider for the Android TV home;
 * 2. (local addition) without any, a preview channel the app published to TvProvider, its "Continue
 *    Watching" or "History" one first ([ShelfFeeds.preview]): on Fire OS no Android TV home asks
 *    apps for Watch Next, and Stremio, for one, keeps what was being watched in a channel there;
 * 3. TMDB's popular titles on that streaming service in France, with the user's own TMDB key
 *    ([ShelfFeeds.SERVICES]);
 * 4. for two Chinese apps, the service's public web API: B站 popular videos, 斗鱼 live rooms.
 * An app that publishes neither to TvProvider (Plex, SmartTube and YouTube on Fire OS) has no
 * shelf: [probe] lists what each app published.
 *
 * TvProvider shows one app's programs to another only if the reader holds READ_TV_LISTINGS (a
 * runtime permission TvProvider defines; granted over adb, AGENTS.md step 4) or the system's
 * ACCESS_ALL_EPG_DATA. Without it every query answers the reader's own rows: nothing. It also
 * refuses any selection from such a reader, so the package is picked with the provider's
 * `package` URI parameter.
 */
object Shelf {
    /**
     * One card of the shelf: [progress] is how far the user got, 0 to 1, or -1 when the source does
     * not say; [shape] is the picture's ([WIDE], [SQUARE] or [TALL]), which sets the row's cards.
     */
    data class Item(val title: String, val meta: String, val image: String, val progress: Float = -1f, val shape: Int = WIDE)

    /** What the shelf shows for one app, under the heading [source] ("Continue Watching"). */
    data class Content(val source: String, val items: List<Item>)

    const val WIDE = 0      // 16:9 stills
    const val SQUARE = 1    // album covers
    const val TALL = 2      // 2:3 posters

    /** Not in the SDK's Manifest.permission: TvProvider declares it ("dangerous"). */
    const val READ_TV_LISTINGS = "android.permission.READ_TV_LISTINGS"

    private const val TAG = "Shelf"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"
    /** Web and TMDB lists in memory. */
    private const val TTL = 15 * 60_000L
    /** TvProvider answers (cheap to ask again, and they change as soon as something is watched), and failures. */
    private const val SHORT_TTL = 2 * 60_000L
    /** TMDB lists on disk: popularity moves slowly, and every list costs two calls on the user's key. */
    private const val TMDB_TTL = 24 * 3600_000L
    /** Art smaller than this would show as a blur even on a card. */
    private const val MIN_SIDE = 96
    private const val MAX_IMAGE = 12L * 1024 * 1024

    private class Web(val name: String, val fetch: () -> List<Item>)

    private val web = mapOf(
        "com.xiaodianshi.tv.yst" to Web("Bilibili · Trending", ::bilibili),
        "com.douyu.xl.douyutv" to Web("Douyu · Live", ::douyu),
    )

    /** An answer kept until [until] (elapsed-independent wall time); a null content means "nothing here". */
    private class Cached(val until: Long, val content: Content?)

    /** TvProvider answers, dropped whenever the home screen comes back ([onHomeResumed]). */
    private val tvCache = HashMap<String, Cached>()
    /** TMDB and web answers. */
    private val remoteCache = HashMap<String, Cached>()

    @Volatile private var tvReadable: Boolean? = null
    /** No TvProvider on this TV (some Chinese firmwares), or it refused: never ask again in this process. */
    @Volatile private var tvMissing = false
    @Volatile private var tvLogged = false

    private fun fresh(map: HashMap<String, Cached>, pkg: String): Cached? = synchronized(map) {
        map[pkg]?.takeIf { System.currentTimeMillis() < it.until }
    }

    private fun keep(map: HashMap<String, Cached>, pkg: String, content: Content?, ttl: Long) = synchronized(map) {
        map[pkg] = Cached(System.currentTimeMillis() + ttl, content)
    }

    /**
     * Whether the shelf may have something for [pkg]. Cheap, for every focus change: false only when
     * no source applies or each one already answered "nothing" a moment ago. [load] gives the answer.
     */
    fun has(ctx: Context, pkg: String): Boolean {
        val prefs = Prefs(ctx)
        val mode = prefs.shelfMode
        if (mode == Prefs.SHELF_OFF) return false
        // Watch Next only counts while "Continuer à regarder" is on; TMDB and the web sources only
        // while the Top Shelf setting allows them (Réglages → Top Shelf).
        val watchNext = prefs.watchNext
        val tv = if (watchNext) fresh(tvCache, pkg) else null
        val remote = if (mode == Prefs.SHELF_ALL) fresh(remoteCache, pkg) else null
        if (tv?.content != null || remote?.content != null) return true
        val tvMaybe = watchNext && tv == null && canReadTv(ctx)
        val remoteMaybe = mode == Prefs.SHELF_ALL && remote == null &&
            (pkg in web || (pkg in ShelfFeeds.SERVICES && prefs.tmdbKey.isNotEmpty()))
        return tvMaybe || remoteMaybe
    }

    /** The last answer's source name for [pkg], or "" (see [Content.source]). */
    fun sourceName(pkg: String): String =
        (fresh(tvCache, pkg)?.content ?: fresh(remoteCache, pkg)?.content)?.source.orEmpty()

    /** What the shelf shows for [pkg], or null when no source has anything. Blocking: network and TvProvider. */
    fun load(ctx: Context, pkg: String): Content? {
        val prefs = Prefs(ctx)
        val mode = prefs.shelfMode
        if (mode == Prefs.SHELF_OFF) return null
        if (prefs.watchNext) {
            val local = fresh(tvCache, pkg) ?: Cached(0, tv(ctx, pkg)).also { keep(tvCache, pkg, it.content, SHORT_TTL) }
            local.content?.let { return it }
        }
        if (mode != Prefs.SHELF_ALL) return null
        fresh(remoteCache, pkg)?.let { return it.content }
        val remote = try {
            tmdb(ctx, pkg) ?: web[pkg]?.let { w -> w.fetch().takeIf { it.isNotEmpty() }?.let { Content(w.name, it) } }
        } catch (e: Exception) {
            Log.w(TAG, "$pkg failed", e)
            null
        }
        keep(remoteCache, pkg, remote, if (remote != null) TTL else SHORT_TTL)
        return remote
    }

    /**
     * Back on the home screen: what the user just watched may have changed the Watch Next row, and
     * READ_TV_LISTINGS may have been granted in the meantime.
     */
    fun onHomeResumed() {
        synchronized(tvCache) { tvCache.clear() }
        tvReadable = null
    }

    // -------------------------------------------------------------- TvProvider

    private fun canReadTv(ctx: Context): Boolean {
        if (tvMissing) return false
        tvReadable?.let { return it }
        val ok = ctx.checkSelfPermission(READ_TV_LISTINGS) == PackageManager.PERMISSION_GRANTED
        if (!ok) logTvOnce("READ_TV_LISTINGS not granted: other apps' Watch Next rows are unavailable")
        tvReadable = ok
        return ok
    }

    private fun logTvOnce(msg: String) {
        if (tvLogged) return
        tvLogged = true
        Log.i(TAG, msg)
    }

    private fun tv(ctx: Context, pkg: String): Content? {
        if (!canReadTv(ctx)) return null
        return try {
            val next = rows(ctx, TvContract.WatchNextPrograms.CONTENT_URI, pkg, WATCH_NEXT_COLUMNS) ?: return null
            val label = appLabel(ctx, pkg)
            ShelfFeeds.watchNext(next).takeIf { it.isNotEmpty() }?.let {
                return Content(ShelfFeeds.watchNextLabel(next), it)
            }
            val channels = channels(ctx, pkg)
            val programs = if (channels.isEmpty()) emptyList() else rows(ctx, TvContract.PreviewPrograms.CONTENT_URI, pkg, PREVIEW_COLUMNS).orEmpty()
            // Why a shelf is empty, for `logcat -s Shelf`: most often the app published nothing.
            Log.i(TAG, "$pkg: ${next.size} Watch Next rows, ${channels.size} channels, ${programs.size} preview programs")
            ShelfFeeds.preview(channels, programs)?.let { (name, items) ->
                Log.i(TAG, "$pkg: “$name”, ${items.size} items")
                // The heading is the channel's own name ("Continue Watching"; Spotify's only one is "Spotify").
                Content(name.ifEmpty { label }, items)
            }
        } catch (e: SecurityException) {
            tvMissing = true
            logTvOnce("TvProvider refused: ${e.message}")
            null
        } catch (e: Exception) {
            Log.w(TAG, "TvProvider $pkg failed", e)
            null
        }
    }

    /** [base] narrowed to [pkg] with TvProvider's own `package` parameter (TvContract.PARAM_PACKAGE, hidden). */
    private fun query(ctx: Context, base: Uri, pkg: String, columns: Array<String>): Cursor? {
        val uri = base.buildUpon().appendQueryParameter("package", pkg).build()
        val c = try {
            ctx.contentResolver.query(uri, columns, null, null, null)
        } catch (e: IllegalArgumentException) {
            // A firmware's TvProvider without one of these columns: take whatever it has.
            ctx.contentResolver.query(uri, null, null, null, null)
        }
        if (c == null) {
            tvMissing = true
            logTvOnce("no TvProvider on this TV")
        }
        return c
    }

    // Program columns Watch Next shares with preview programs: the same names, read from Watch Next only.
    private val PROGRAM_COLUMNS = arrayOf(
        TvContract.PreviewPrograms.COLUMN_TITLE,
        TvContract.PreviewPrograms.COLUMN_EPISODE_TITLE,
        TvContract.PreviewPrograms.COLUMN_SEASON_DISPLAY_NUMBER,
        TvContract.PreviewPrograms.COLUMN_EPISODE_DISPLAY_NUMBER,
        TvContract.PreviewPrograms.COLUMN_SHORT_DESCRIPTION,
        TvContract.PreviewPrograms.COLUMN_POSTER_ART_URI,
        TvContract.PreviewPrograms.COLUMN_POSTER_ART_ASPECT_RATIO,
        TvContract.PreviewPrograms.COLUMN_THUMBNAIL_URI,
        TvContract.PreviewPrograms.COLUMN_THUMBNAIL_ASPECT_RATIO,
        TvContract.PreviewPrograms.COLUMN_TYPE,
        TvContract.PreviewPrograms.COLUMN_BROWSABLE,
        TvContract.PreviewPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS,
        TvContract.PreviewPrograms.COLUMN_DURATION_MILLIS,
        TvContract.PreviewPrograms.COLUMN_RELEASE_DATE,
    )
    private val WATCH_NEXT_COLUMNS = PROGRAM_COLUMNS + arrayOf(
        TvContract.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS,
        TvContract.WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE,
    )

    private val PREVIEW_COLUMNS = PROGRAM_COLUMNS + arrayOf(
        TvContract.PreviewPrograms._ID,
        TvContract.PreviewPrograms.COLUMN_CHANNEL_ID,
        TvContract.PreviewPrograms.COLUMN_WEIGHT,
    )

    /** The channels [pkg] published; the live TV ones among them have no preview programs. */
    private fun channels(ctx: Context, pkg: String): List<ShelfFeeds.TvChannel> =
        query(ctx, TvContract.Channels.CONTENT_URI, pkg, arrayOf(TvContract.Channels._ID, TvContract.Channels.COLUMN_DISPLAY_NAME))?.use { c ->
            val out = ArrayList<ShelfFeeds.TvChannel>()
            while (c.moveToNext() && out.size < 100) out += ShelfFeeds.TvChannel(c.long(TvContract.Channels._ID, -1), c.str(TvContract.Channels.COLUMN_DISPLAY_NAME))
            out
        }.orEmpty()

    private fun rows(ctx: Context, base: Uri, pkg: String, columns: Array<String>): List<ShelfFeeds.TvRow>? =
        query(ctx, base, pkg, columns)?.use { c ->
            val out = ArrayList<ShelfFeeds.TvRow>()
            // A few hundred rows at most; more would only be older entries.
            while (c.moveToNext() && out.size < 400) out += ShelfFeeds.TvRow(
                title = c.str(TvContract.PreviewPrograms.COLUMN_TITLE),
                episodeTitle = c.str(TvContract.PreviewPrograms.COLUMN_EPISODE_TITLE),
                season = c.str(TvContract.PreviewPrograms.COLUMN_SEASON_DISPLAY_NUMBER),
                episode = c.str(TvContract.PreviewPrograms.COLUMN_EPISODE_DISPLAY_NUMBER),
                description = c.str(TvContract.PreviewPrograms.COLUMN_SHORT_DESCRIPTION),
                poster = c.str(TvContract.PreviewPrograms.COLUMN_POSTER_ART_URI),
                posterRatio = c.long(TvContract.PreviewPrograms.COLUMN_POSTER_ART_ASPECT_RATIO, -1).toInt(),
                thumbnail = c.str(TvContract.PreviewPrograms.COLUMN_THUMBNAIL_URI),
                thumbnailRatio = c.long(TvContract.PreviewPrograms.COLUMN_THUMBNAIL_ASPECT_RATIO, -1).toInt(),
                type = c.long(TvContract.PreviewPrograms.COLUMN_TYPE, -1).toInt(),
                browsable = c.long(TvContract.PreviewPrograms.COLUMN_BROWSABLE, 1) != 0L,
                positionMs = c.long(TvContract.PreviewPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS, 0),
                durationMs = c.long(TvContract.PreviewPrograms.COLUMN_DURATION_MILLIS, 0),
                releaseDate = c.str(TvContract.PreviewPrograms.COLUMN_RELEASE_DATE),
                engagedAt = c.long(TvContract.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS, 0),
                watchNextType = c.long(TvContract.WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE, -1).toInt(),
                id = c.long(TvContract.PreviewPrograms._ID, 0),
                channelId = c.long(TvContract.PreviewPrograms.COLUMN_CHANNEL_ID, -1),
                weight = c.long(TvContract.PreviewPrograms.COLUMN_WEIGHT, Long.MIN_VALUE),
            )
            out
        }

    // Cursor.getInt answers 0 for NULL, which is a real value here (ASPECT_RATIO_16_9, TYPE_MOVIE).
    private fun Cursor.str(col: String): String? =
        getColumnIndex(col).takeIf { it >= 0 && !isNull(it) }?.let { getString(it) }

    private fun Cursor.long(col: String, def: Long): Long =
        getColumnIndex(col).takeIf { it >= 0 && !isNull(it) }?.let { runCatching { getLong(it) }.getOrNull() } ?: def

    private fun appLabel(ctx: Context, pkg: String): String = runCatching {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: ShelfFeeds.SERVICES[pkg]?.name ?: pkg

    /**
     * What every app published to TvProvider, written to `logcat -s Shelf` on request (CONFIG
     * `shelf_probe`): the channels, and each program's id, weight and the start of its title, in
     * the provider's order. An app missing from it published nothing, and has no shelf.
     */
    fun probe(ctx: Context) {
        Log.i(TAG, "probe: READ_TV_LISTINGS ${if (ctx.checkSelfPermission(READ_TV_LISTINGS) == PackageManager.PERMISSION_GRANTED) "granted" else "not granted"}")
        fun list(name: String, uri: Uri, line: (Cursor) -> String) = try {
            val c = ctx.contentResolver.query(uri, null, null, null, null)
            if (c == null) Log.i(TAG, "probe $name: no TvProvider") else c.use {
                Log.i(TAG, "probe $name: ${c.count}")
                while (c.moveToNext() && c.position < 300) Log.i(TAG, "probe $name: ${c.str("package_name")} ${line(c)}")
            }
        } catch (e: Exception) {
            Log.i(TAG, "probe $name: $e")
        }
        fun program(c: Cursor) = "id=${c.long("_id", -1)} weight=${c.str("weight")} type=${c.long("type", -1)} " +
            "at=${c.long("last_playback_position_millis", 0)}/${c.long("duration_millis", 0)} “${c.str("title")?.take(24)}”"
        list("channel", TvContract.Channels.CONTENT_URI) { "id=${it.long("_id", -1)} ${it.str("type")} “${it.str("display_name")}”" }
        list("watch_next", TvContract.WatchNextPrograms.CONTENT_URI) { "engaged=${it.long("last_engagement_time_utc_millis", 0)} ${program(it)}" }
        list("preview", TvContract.PreviewPrograms.CONTENT_URI) { "channel=${it.long("channel_id", -1)} ${program(it)}" }
    }

    // -------------------------------------------------------------------- TMDB

    private fun tmdbDir(ctx: Context) = File(ctx.cacheDir, "tmdb")

    /** Saves the TMDB key ("" removes it) and forgets every list fetched with the previous one. */
    fun setTmdbKey(ctx: Context, key: String) {
        Prefs(ctx).tmdbKey = key.trim()
        tmdbDir(ctx).deleteRecursively()
        synchronized(remoteCache) { ShelfFeeds.SERVICES.keys.forEach { remoteCache.remove(it) } }
    }

    /** Whether TMDB accepts [key]: true or false, or null when TMDB could not be reached. Blocking. */
    fun checkTmdbKey(key: String): Boolean? = try {
        get(ShelfFeeds.withKey(ShelfFeeds.TMDB_CHECK, key), tmdbHeaders(key))
        true
    } catch (e: HttpError) {
        if (e.code == 401) false else null
    } catch (e: Exception) {
        null
    }

    private fun tmdbHeaders(key: String) =
        if (ShelfFeeds.isBearer(key)) mapOf("Authorization" to "Bearer $key", "Accept" to "application/json")
        else mapOf("Accept" to "application/json")

    private fun tmdb(ctx: Context, pkg: String): Content? {
        val service = ShelfFeeds.SERVICES[pkg] ?: return null
        val key = Prefs(ctx).tmdbKey
        if (key.isEmpty()) return null
        val file = File(tmdbDir(ctx).apply { mkdirs() }, "$pkg.json")
        val stale = if (file.exists()) ShelfFeeds.itemsFromJson(file.readText()) else emptyList()
        var items = stale.takeIf { System.currentTimeMillis() - file.lastModified() < TMDB_TTL }.orEmpty()
        if (items.isEmpty()) {
            fun fetch(kind: String) = try {
                get(ShelfFeeds.withKey(ShelfFeeds.discoverUrl(kind, service.providers), key), tmdbHeaders(key)).decodeToString()
            } catch (e: Exception) {
                // Never the URL: it carries the key.
                Log.w(TAG, "TMDB ${service.name} $kind: ${e.javaClass.simpleName} ${e.message?.replace(key, "…")}")
                null
            }
            items = ShelfFeeds.tmdb(fetch("movie"), fetch("tv"))
            if (items.isNotEmpty()) {
                val tmp = File(file.path + ".part")
                tmp.writeText(ShelfFeeds.itemsToJson(items))
                tmp.renameTo(file)
            } else {
                // Offline, or TMDB down: yesterday's list beats an empty shelf.
                items = stale
            }
        }
        // TMDB's terms ask for its credit, and JustWatch's for the availability data behind with_watch_providers.
        return items.takeIf { it.isNotEmpty() }?.let { Content("Trending on ${service.name} · TMDB, JustWatch", it) }
    }

    // ------------------------------------------------------------------ pictures

    /**
     * An item's picture for a shelf card of [w] × [h] px: web art, or the `content://` /
     * `android.resource://` art an app published to TvProvider, downloaded once, kept on disk and
     * decoded no larger than the card needs. Blocking.
     */
    fun card(ctx: Context, url: String, w: Int, h: Int): Bitmap? {
        val dir = File(ctx.cacheDir, "shelf").apply { mkdirs() }
        val f = File(dir, Integer.toHexString(url.hashCode()) + ".jpg")
        if (!f.exists()) try {
            val scheme = Uri.parse(url).scheme?.lowercase()
            val bytes = when (scheme) {
                "https", "http" -> get(url)
                // Other apps write these rows: never file:// (that would read this app's own files).
                "content", "android.resource" -> ctx.contentResolver.openInputStream(Uri.parse(url))?.use { capped(it) }
                else -> null
            } ?: return null
            val tmp = File(dir, f.name + ".part")
            tmp.writeBytes(bytes)
            tmp.renameTo(f)
            // Keep the cache small: the newest 60 pictures.
            dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(60)?.forEach { it.delete() }
        } catch (e: Exception) {
            Log.w(TAG, "image $url failed: $e")
            return null
        }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        if (o.outWidth < MIN_SIDE || o.outHeight < MIN_SIDE) return null
        // The smallest power-of-two reduction that still covers the card: art published to TvProvider can be 4K.
        var sample = 1
        while (o.outWidth / (sample * 2) >= w && o.outHeight / (sample * 2) >= h) sample *= 2
        val b = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        // Start the GPU upload now, off the frame that first shows it.
        return (if (b.width > b.height) trimBars(b) else b).also { it.prepareToDraw() }
    }

    /** Live-stream covers are often letterboxed; cut the black bars so the picture fills its card. */
    private fun trimBars(b: Bitmap): Bitmap {
        fun dark(y: Int): Boolean {
            var max = 0
            for (k in 0 until 32) {
                val c = b.getPixel(k * (b.width - 1) / 31, y)
                max = maxOf(max, (c shr 16) and 255, (c shr 8) and 255, c and 255)
            }
            return max < 28
        }
        var top = 0
        while (top < b.height / 4 && dark(top)) top++
        var bottom = b.height
        while (bottom > b.height * 3 / 4 && dark(bottom - 1)) bottom--
        if (top < 4 && b.height - bottom < 4) return b
        return Bitmap.createBitmap(b, 0, top, b.width, bottom - top)
    }

    // --------------------------------------------------------------------- web

    private fun bilibili(): List<Item> {
        val list = JSONObject(get("https://api.bilibili.com/x/web-interface/popular?ps=12&pn=1").decodeToString())
            .getJSONObject("data").getJSONArray("list")
        return (0 until list.length()).map { list.getJSONObject(it) }.map { v ->
            Item(
                v.optString("title"),
                "${v.getJSONObject("owner").optString("name")} · ${count(v.getJSONObject("stat").optLong("view"))} vues",
                v.optString("pic").replace("http://", "https://") + "@1280w_720h_1c.jpg",
            )
        }
    }

    private fun douyu(): List<Item> {
        val list = JSONObject(get("https://www.douyu.com/japi/weblist/apinc/allpage/6/1").decodeToString())
            .getJSONObject("data").getJSONArray("rl")
        return (0 until list.length()).map { list.getJSONObject(it) }
            .filter { it.optString("rs16").isNotEmpty() }
            .take(12)
            .map { r ->
                Item(
                    r.optString("rn"),
                    "${r.optString("nn")} · ${r.optString("c2name")} · popularity ${count(r.optLong("ol"))}",
                    // "/dy4" is the 1280×720 JPEG rendition of the AVIF cover.
                    r.optString("rs16").substringBeforeLast('/') + "/dy4",
                )
            }
    }

    private fun count(n: Long) = when {
        n >= 1_000_000 -> "%.1f M".format(n / 1_000_000.0)
        n >= 1_000 -> "%.1f k".format(n / 1_000.0)
        else -> n.toString()
    }

    private class HttpError(val code: Int) : IOException("HTTP $code")

    private fun get(url: String, headers: Map<String, String> = emptyMap()): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 5000
        c.readTimeout = 8000
        c.setRequestProperty("User-Agent", UA)
        // B站's API answers with an empty body when sent a Referer from outside its pages.
        if ("douyu" in url) c.setRequestProperty("Referer", "https://www.douyu.com/")
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        try {
            if (c.responseCode != 200) throw HttpError(c.responseCode)
            return c.inputStream.use { capped(it) }
        } finally {
            c.disconnect()
        }
    }

    /** Reads at most [MAX_IMAGE] bytes: a picture link is anyone's to write, in TvProvider. */
    private fun capped(input: InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > MAX_IMAGE) throw IOException("larger than ${MAX_IMAGE / 1024 / 1024} MB")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}

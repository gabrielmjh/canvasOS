package com.getisolated.canvasos

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.widget.LinearLayout
import android.widget.Toast
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Local addition: the iPhone's own Apple TV Remote (Control Center) driving this TV
 * ([Prefs.appleRemote]). canvasOS announces an Apple TV on the local network (Companion Link,
 * `_companion-link._tcp`), pairs with the phone by a four-digit code shown on the TV, and turns
 * what the remote sends into key presses.
 *
 * The protocol is Apple's, not published; this follows pyatv's Companion server and the
 * linux-apple-remote / windows-apple-remote bridges (all MIT): HomeKit-style pair-setup (the code,
 * [AppleRemoteSrp]) and pair-verify (Ed25519, X25519), then ChaCha20-Poly1305 frames of OPACK
 * ([Opack]); `_hidC` carries buttons and `_hidT` the touch pad. An iOS update can change it.
 *
 * Keys: canvasOS may press keys into its own screens only. With another app in front they go
 * through [KeyHelper], which the debug shell runs ([helperCommand]); without it the remote works
 * in canvasOS and Home still comes home.
 *
 * A phone must know the code on the TV to pair; [MAX_FAILS] wrong codes close pairing for
 * [LOCK_MS]. Paired phones are kept in the app's private files with this TV's identity.
 */
object AppleRemote {
    private const val TAG = "canvasOSAppleRemote"
    const val HELPER_PORT = 19081
    private const val MODEL = "AppleTV14,1"
    private const val SOURCE_VERSION = "715.2"
    private const val RP_FLAGS = "0x36782"
    private val SERVICES = listOf(
        "com.apple.tvremoteservices", "com.apple.bluetooth.remote", "com.apple.siri.wakeup",
        "com.apple.home.messaging", "com.apple.workflow.remotewidgets", "com.apple.devicediscoveryui.rapportwake",
    )
    /** Play, pause, next, previous, volume. */
    private const val MEDIA_FLAGS = 0x0001 or 0x0002 or 0x0004 or 0x0008 or 0x0100
    private const val MAX_FAILS = 5
    private const val LOCK_MS = 10 * 60_000L
    private const val MAX_FRAME = 1 shl 20

    // TLV8 tags of HomeKit pairing.
    private const val IDENTIFIER = 1
    private const val SALT = 2
    private const val PUBLIC = 3
    private const val PROOF = 4
    private const val ENCRYPTED = 5
    private const val SEQ = 6
    private const val ERROR = 7
    private const val SIGNATURE = 10
    private const val NAME = 17
    private val AUTH_FAILED = byteArrayOf(2)

    /** The remote's button codes, as Android keys. 10 Siri, 11 to 13 screen saver, sleep and wake: left alone. */
    private val BUTTONS = mapOf(
        1 to KeyEvent.KEYCODE_DPAD_UP, 2 to KeyEvent.KEYCODE_DPAD_DOWN, 3 to KeyEvent.KEYCODE_DPAD_LEFT, 4 to KeyEvent.KEYCODE_DPAD_RIGHT,
        5 to KeyEvent.KEYCODE_BACK, 6 to KeyEvent.KEYCODE_DPAD_CENTER, 7 to KeyEvent.KEYCODE_HOME,
        8 to KeyEvent.KEYCODE_VOLUME_UP, 9 to KeyEvent.KEYCODE_VOLUME_DOWN, 14 to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        15 to KeyEvent.KEYCODE_CHANNEL_UP, 16 to KeyEvent.KEYCODE_CHANNEL_DOWN, 17 to KeyEvent.KEYCODE_MENU,
        18 to KeyEvent.KEYCODE_VOLUME_MUTE, 19 to KeyEvent.KEYCODE_POWER,
    )
    /** Held down for as long as the phone holds them: a long press on OK is the launcher's own. */
    private val HELD = setOf(KeyEvent.KEYCODE_DPAD_CENTER)
    /** Repeat while held, as a remote's do. */
    private val REPEATING = setOf(
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN,
    )
    private const val REPEAT_DELAY_MS = 450L
    private const val REPEAT_MS = 120L
    /** The share of the touch pad a finger crosses before the focus moves, and for each move after the first. */
    /** The first move of a swipe takes this much more travel than those after it, so a tap that slides a little moves nothing. */
    private const val FIRST_STEP = 1.3
    private const val MAX_TEXT = 1024

    private lateinit var app: Context
    private lateinit var identity: Identity
    @Volatile private var server: ServerSocket? = null
    private val main = Handler(Looper.getMainLooper())
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val random = SecureRandom()
    @Volatile private var fails = 0
    @Volatile private var lockedUntil = 0L

    val isRunning: Boolean get() = server?.isClosed == false
    val paired: Int get() = if (::identity.isInitialized) identity.clients.size else 0
    val helper: Boolean get() = Keys.linked

    /** Starts listening and announcing, when [Prefs.appleRemote] is on. Returns at once. */
    fun start(ctx: Context) {
        val c = ctx.applicationContext
        Thread({ open(c) }, "apple-remote").start()
    }

    @Synchronized
    private fun open(c: Context) {
        if (isRunning || !Prefs(c).appleRemote) return
        app = c
        try {
            identity = Identity(File(c.filesDir, "apple_remote.json"))
            // The same port every time when it is free: a phone that remembers the last one still finds the TV.
            val ss = runCatching { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(identity.port)) } }.getOrElse { ServerSocket(0) }
            server = ss
            Thread({ accept(ss) }, "apple-remote-accept").start()
            announce(c, ss.localPort)
            Log.i(TAG, "listening on ${ss.localPort}, ${identity.clients.size} phone(s) paired")
        } catch (t: Throwable) {
            Log.w(TAG, "could not start", t)
        }
    }

    @Synchronized
    fun stop() {
        if (!::app.isInitialized) return
        Mdns.serve(app, null)
        server?.let { runCatching { it.close() } }
        server = null
    }

    /** Forgets every paired phone: each must enter a new code. */
    fun forget(ctx: Context, only: String? = null) {
        Identity(File(ctx.applicationContext.filesDir, "apple_remote.json")).apply { if (only == null) clients.clear() else clients.remove(only); save() }
        if (isRunning) { stop(); start(ctx) }
    }

    /**
     * What the debug shell runs to press keys in other apps ([KeyHelper]); it keeps running until
     * the TV restarts. The token is a secret of this TV and is in no command or log: it waits in a
     * file the helper reads once and deletes.
     */
    fun helperCommand(ctx: Context): String {
        val p = Prefs(ctx)
        if (p.remoteKeyToken.length < 32) p.remoteKeyToken = ByteArray(16).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val file = File(ctx.getExternalFilesDir(null), "keyhelper.token")
        file.writeText(p.remoteKeyToken)
        return "CLASSPATH=${ctx.packageCodePath} CANVAS_KEY_TOKEN_FILE=${file.path} nohup app_process / --nice-name=canvaskeyd " +
            "${KeyHelper::class.java.name} $HELPER_PORT >/dev/null 2>&1 &"
    }

    /** Through the app's own responder ([Mdns.serve] says why), which also follows network changes. */
    private fun announce(c: Context, port: Int) {
        val name = Prefs(c).appleRemoteName
        Mdns.serve(c, Mdns.Service("_companion-link._tcp.local", name, port, identity.txt().map { (k, v) -> "$k=$v" }))
        Log.i(TAG, "announced as \"$name\"")
    }

    private fun accept(ss: ServerSocket) {
        while (!ss.isClosed) {
            val s = try { ss.accept() } catch (e: IOException) { break }
            Thread({ Session(s).run() }, "apple-remote-phone").start()
        }
    }

    // ---- This TV as the phone knows it ----

    private class Identity(private val file: File) {
        val id: String
        val seed: ByteArray
        /** Paired phones: their identifier and long-term public key, in hex. */
        val clients = LinkedHashMap<String, String>()

        init {
            val o = runCatching { JSONObject(file.readText()) }.getOrNull() ?: JSONObject()
            id = o.optString("id").ifEmpty { UUID.randomUUID().toString().uppercase() }
            seed = o.optString("seed").takeIf { it.length == 64 }?.let { unhex(it) } ?: ByteArray(32).also { SecureRandom().nextBytes(it) }
            o.optJSONObject("clients")?.let { c -> c.keys().forEach { clients[it] = c.getString(it) } }
            save()
        }

        private val key = Ed25519PrivateKeyParameters(seed, 0)
        val publicKey: ByteArray = key.generatePublicKey().encoded
        private val digest = hex(sha256(seed))
        /** This TV's own port, in the range no service is assigned to. */
        val port = 49152 + digest.substring(60, 64).toInt(16) % 16000

        @Synchronized
        fun save() {
            val o = JSONObject().put("version", 1).put("id", id).put("seed", hex(seed)).put("clients", JSONObject(clients as Map<*, *>))
            val tmp = File(file.path + ".tmp")
            tmp.writeText(o.toString())
            tmp.renameTo(file)
        }

        fun sign(msg: ByteArray): ByteArray = Ed25519Signer().apply { init(true, key); update(msg, 0, msg.size) }.generateSignature()

        /** The announcement's properties: an Apple TV 4K's, with identifiers of this TV's own. */
        fun txt(): Map<String, String> = linkedMapOf(
            "rpMac" to "2", "rpFl" to RP_FLAGS, "rpMd" to MODEL, "rpVr" to SOURCE_VERSION,
            "rpHN" to digest.substring(0, 12), "rpHA" to digest.substring(12, 24), "rpAD" to digest.substring(24, 36),
            "rpHI" to digest.substring(36, 48), "rpBA" to digest.substring(48, 60).chunked(2).joinToString(":").uppercase(),
            "rpMRtID" to id,
        )

        private fun uuid(label: String): String {
            val h = hex(sha256(seed + label.toByteArray())).substring(0, 32)
            return "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}".uppercase()
        }

        fun systemInfo(name: String, port: Int): Map<String, Any?> {
            val t = txt()
            return linkedMapOf(
                "name" to name, "model" to MODEL, "_sv" to SOURCE_VERSION, "_i" to t["rpHI"], "_idsID" to uuid("ids"),
                "_pubID" to t["rpBA"], "_mrID" to id, "_mRtID" to id, "_lP" to port, "_stA" to SERVICES,
                "_sf" to 65536, "_bf" to 1920, "_cf" to 512, "_clFl" to 128, "_msSt" to 1, "_msRo" to 1, "_dCapF" to 1,
                "_siriInfo" to linkedMapOf(
                    "collectorElectionVersion" to 1.0,
                    "peerData" to linkedMapOf(
                        "productType" to MODEL, "userInterfaceIdiom" to "ZEUS", "userAssignedDeviceName" to name,
                        "assistantIdentifier" to uuid("assistant"), "sharedUserIdentifier" to uuid("user"),
                        "isLocationSharingDevice" to false, "isSiriCloudSyncEnabled" to false,
                    ),
                    "audio-session-coordination.system-info" to linkedMapOf(
                        "isSupportedAndEnabled" to false, "mediaRemoteGroupIdentifier" to uuid("group"), "mediaRemoteRouteIdentifier" to id,
                    ),
                ),
            )
        }
    }

    // ---- One phone's connection ----

    private class Verify(val clientPub: ByteArray, val serverPub: ByteArray, val sessionKey: ByteArray, val out: ByteArray, val inp: ByteArray)

    private class Session(private val sock: Socket) {
        private val input = DataInputStream(BufferedInputStream(sock.getInputStream()))
        private val output = sock.getOutputStream()
        private val name = Prefs(app).appleRemoteName
        private var outKey: ByteArray? = null
        private var inKey: ByteArray? = null
        private var outCount = 0L
        private var inCount = 0L
        private var srp: AppleRemoteSrp? = null
        private var verify: Verify? = null
        private var padW = 1000.0
        private var padH = 1000.0
        private var anchor: DoubleArray? = null
        private var stepped = false
        /** [Prefs.appleRemoteSwipe], read when a finger comes down. */
        private var swipe = 0.2
        private var held: Int? = null
        private var repeating: Int? = null
        private var repeat: ScheduledFuture<*>? = null
        private var volume = 0.5
        private val seen = HashSet<String>()

        fun run() {
            try {
                sock.tcpNoDelay = true
                val header = ByteArray(4)
                while (true) {
                    input.readFully(header)
                    val len = ((header[1].toInt() and 0xFF) shl 16) or ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
                    if (len > MAX_FRAME) break
                    val raw = ByteArray(len)
                    input.readFully(raw)
                    frame(header, raw)
                }
            } catch (e: IOException) {
                // The phone left.
            } catch (t: Throwable) {
                Log.w(TAG, "connection closed: $t")
            } finally {
                release()
                Typing.leave(this)
                runCatching { sock.close() }
            }
        }

        private fun frame(header: ByteArray, raw: ByteArray) {
            val type = header[0].toInt() and 0xFF
            val key = inKey
            val payload = if (key != null && raw.isNotEmpty()) chacha(Cipher.DECRYPT_MODE, key, counter(inCount++), raw, header) else raw
            if (type !in 3..9 || payload.isEmpty()) return
            val m = Opack.unpack(payload) as? Map<*, *> ?: return
            when (type) {
                3, 4 -> setup(m)
                5, 6 -> verify(m)
                8 -> if (key != null) message(m)
            }
        }

        @Synchronized
        private fun send(type: Int, m: Map<String, Any?>) {
            val body = Opack.pack(m)
            val key = outKey
            val len = body.size + if (key != null) 16 else 0
            val header = byteArrayOf(type.toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte())
            output.write(header + if (key != null) chacha(Cipher.ENCRYPT_MODE, key, counter(outCount++), body, header) else body)
            output.flush()
        }

        /** Pair-setup: the code on the TV proves the phone's owner sees this screen. */
        private fun setup(m: Map<*, *>) {
            val pd = tlvRead(m["_pd"] as? ByteArray ?: return)
            when (pd[SEQ]?.firstOrNull()?.toInt()) {
                1 -> {
                    if (SystemClock.elapsedRealtime() < lockedUntil) {
                        Log.w(TAG, "pairing refused: too many wrong codes")
                        sock.close()
                        return
                    }
                    val code = "%04d".format(random.nextInt(10000))
                    val s = AppleRemoteSrp(code)
                    srp = s
                    showCode(code)
                    send(4, mapOf("_pd" to tlvWrite(SEQ to byteArrayOf(2), SALT to s.salt, PUBLIC to s.public, 27 to byteArrayOf(1)), "_pwTy" to 1))
                }
                3 -> {
                    val s = srp ?: return
                    hideCode()
                    val proof = s.proof(pd[PUBLIC] ?: return, pd[PROOF] ?: return)
                    if (proof == null) {
                        srp = null
                        if (++fails >= MAX_FAILS) { fails = 0; lockedUntil = SystemClock.elapsedRealtime() + LOCK_MS }
                        send(4, mapOf("_pd" to tlvWrite(ERROR to AUTH_FAILED, SEQ to byteArrayOf(4))))
                    } else {
                        fails = 0
                        send(4, mapOf("_pd" to tlvWrite(PROOF to proof, SEQ to byteArrayOf(4))))
                    }
                }
                5 -> {
                    val k = srp?.key ?: return
                    val sessionKey = hkdf("Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info", k)
                    val tlv = tlvRead(chacha(Cipher.DECRYPT_MODE, sessionKey, label("PS-Msg05"), pd[ENCRYPTED] ?: return, null))
                    val clientId = tlv[IDENTIFIER] ?: return
                    val clientKey = tlv[PUBLIC] ?: return
                    val phoneX = hkdf("Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info", k)
                    if (!verified(clientKey, phoneX + clientId + clientKey, tlv[SIGNATURE] ?: return)) { sock.close(); return }
                    val tvX = hkdf("Pair-Setup-Accessory-Sign-Salt", "Pair-Setup-Accessory-Sign-Info", k)
                    val uid = identity.id.toByteArray()
                    val reply = tlvWrite(
                        IDENTIFIER to uid, PUBLIC to identity.publicKey, SIGNATURE to identity.sign(tvX + uid + identity.publicKey),
                        NAME to Opack.pack(mapOf("name" to name, "model" to MODEL)),
                    )
                    send(4, mapOf("_pd" to tlvWrite(SEQ to byteArrayOf(6), ENCRYPTED to chacha(Cipher.ENCRYPT_MODE, sessionKey, label("PS-Msg06"), reply, null))))
                    identity.clients[String(clientId)] = hex(clientKey)
                    identity.save()
                    Log.i(TAG, "paired with a phone, ${identity.clients.size} in all")
                    srp = null
                    encrypt(hkdf("", "ServerEncrypt-main", k), hkdf("", "ClientEncrypt-main", k))
                }
            }
        }

        /** Pair-verify: a phone paired before proves it holds its key, and this TV its own. */
        private fun verify(m: Map<*, *>) {
            val pd = tlvRead(m["_pd"] as? ByteArray ?: return)
            when (pd[SEQ]?.firstOrNull()?.toInt()) {
                1 -> {
                    val clientPub = pd[PUBLIC] ?: return
                    val mine = X25519PrivateKeyParameters(random)
                    val serverPub = mine.generatePublicKey().encoded
                    val shared = ByteArray(32)
                    mine.generateSecret(X25519PublicKeyParameters(clientPub, 0), shared, 0)
                    val sessionKey = hkdf("Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info", shared)
                    val uid = identity.id.toByteArray()
                    val inner = tlvWrite(IDENTIFIER to uid, SIGNATURE to identity.sign(serverPub + uid + clientPub))
                    verify = Verify(clientPub, serverPub, sessionKey, hkdf("", "ServerEncrypt-main", shared), hkdf("", "ClientEncrypt-main", shared))
                    send(6, mapOf("_pd" to tlvWrite(SEQ to byteArrayOf(2), PUBLIC to serverPub, ENCRYPTED to chacha(Cipher.ENCRYPT_MODE, sessionKey, label("PV-Msg02"), inner, null))))
                }
                3 -> {
                    val v = verify ?: return
                    val known = runCatching {
                        val tlv = tlvRead(chacha(Cipher.DECRYPT_MODE, v.sessionKey, label("PV-Msg03"), pd[ENCRYPTED]!!, null))
                        val id = tlv[IDENTIFIER]!!
                        verified(unhex(identity.clients[String(id)]!!), v.clientPub + id + v.serverPub, tlv[SIGNATURE]!!)
                    }.getOrDefault(false)
                    if (!known) {
                        // Not paired (or forgotten): the phone goes on to ask for the code.
                        send(6, mapOf("_pd" to tlvWrite(SEQ to byteArrayOf(4), ERROR to AUTH_FAILED)))
                        return
                    }
                    send(6, mapOf("_pd" to tlvWrite(SEQ to byteArrayOf(4))))
                    encrypt(v.out, v.inp)
                }
            }
        }

        private fun encrypt(out: ByteArray, inp: ByteArray) {
            outKey = out; inKey = inp; outCount = 0; inCount = 0
        }

        private fun message(m: Map<*, *>) {
            val c = m["_c"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
            var reply: Map<*, *> = emptyMap<String, Any?>()
            val what = m["_i"] as? String
            // For the log (adb logcat -s canvasOSAppleRemote): each kind of message once a connection, by name only, never its content.
            if (what != null && seen.add(what)) Log.i(TAG, "remote says $what (t=${m["_t"]})")
            when (what) {
                "_systemInfo" -> reply = identity.systemInfo(name, sock.localPort)
                "_hidC" -> button(Opack.num(c["_hidC"])?.toInt(), Opack.num(c["_hBtS"])?.toInt())
                "_hidT" -> touch(c)
                "_touchStart" -> {
                    padW = Opack.real(c["_width"])?.takeIf { it > 0 } ?: 1000.0
                    padH = Opack.real(c["_height"])?.takeIf { it > 0 } ?: 1000.0
                    reply = mapOf("_i" to 1) // the remote gives up without a touch device's number
                }
                "_mcc" -> when (Opack.num(c["_mcc"])?.toInt()) {
                    1 -> Keys.press(KeyEvent.KEYCODE_MEDIA_PLAY)
                    2 -> Keys.press(KeyEvent.KEYCODE_MEDIA_PAUSE)
                    3 -> Keys.press(KeyEvent.KEYCODE_MEDIA_NEXT)
                    4 -> Keys.press(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                    5 -> reply = mapOf("_vol" to volume)
                    6 -> {
                        val v = (Opack.real(c["_vol"]) ?: volume).coerceIn(0.0, 1.0)
                        if (v != volume) Keys.press(if (v > volume) KeyEvent.KEYCODE_VOLUME_UP else KeyEvent.KEYCODE_VOLUME_DOWN)
                        volume = v
                    }
                }
                "FetchMediaControlStatus" -> reply = mapOf("MediaControlFlags" to MEDIA_FLAGS)
                "_sessionStart" -> reply = mapOf("_sid" to (random.nextInt().toLong() and 0xFFFFFFFFL))
                "TVRCSessionStart" -> reply = c
                "FetchAttentionState" -> reply = mapOf("state" to 3) // awake
                "_tiStart" -> {
                    Typing.join(this)
                    Log.i(TAG, "text input asked for; the TV's keyboard is ${if (Typing.shown) "up" else "down"}")
                    if (Typing.shown) {
                        reply = mapOf("_tiD" to Typing.field(Typing.text))
                        // A field already open when the phone connects: it is also told as news, which is what brings its keyboard up.
                        timer.schedule({ if (Typing.shown) keyboard(true, fresh = false) }, 400, TimeUnit.MILLISECONDS)
                    }
                }
                "_tiStop" -> Typing.leave(this)
                "_tiC" -> { typed(c); return }
                "_interest" -> if ((c["_regEvents"] as? List<*>)?.contains("_iMC") == true)
                    send(8, mapOf("_i" to "_iMC", "_x" to (m["_x"] ?: 0), "_t" to 1, "_c" to mapOf("_mcF" to MEDIA_FLAGS)))
            }
            // Everything is answered: the remote ends the session on a request nobody handles.
            send(8, mapOf("_x" to (m["_x"] ?: 0), "_t" to 3, "_c" to reply))
        }

        /** The TV's keyboard came up or went: the phone shows or hides its own. A new field starts empty. */
        fun keyboard(on: Boolean, fresh: Boolean = true) {
            if (on && fresh) Typing.text = ""
            runCatching {
                send(8, mapOf("_i" to (if (on) "_tiStarted" else "_tiStopped"), "_x" to 1234, "_t" to 1,
                    "_c" to (if (on) mapOf("_tiD" to Typing.field(Typing.text)) else emptyMap<String, Any?>())))
            }.onSuccess { Log.i(TAG, "told the phone: text field ${if (on) "opened" else "closed"}") }
                .onFailure { Log.w(TAG, "could not tell the phone of the text field: $it") }
        }

        /**
         * The phone's keyboard: each stroke is a keyed archive of what to insert, how many
         * characters to delete first, or the whole text to stand in the field (autocorrect).
         * The field is brought from what it held to what it should hold with Delete and typed keys.
         */
        private fun typed(c: Map<*, *>) {
            if (!Typing.shown) return // no text field is open: nothing is typed into whatever is in front
            val root = Bplist.read(c["_tiD"] as? ByteArray ?: return) as? Map<*, *>
            if (root == null) { Log.w(TAG, "typed text not understood (${(c["_tiD"] as? ByteArray)?.size} bytes)"); return }
            val objects = root["\$objects"] as? List<*> ?: return
            fun at(v: Any?): Any? = if (v is Bplist.Uid) objects.getOrNull(v.n).takeUnless { it == "\$null" } else v
            val ops = at((root["\$top"] as? Map<*, *>)?.get("textOperations")) as? Map<*, *> ?: return
            val whole = at(ops["textToAssert"]) as? String
            val out = at(ops["keyboardOutput"]) as? Map<*, *>
            val insert = at(out?.get("insertionText")) as? String
            val delete = (at(out?.get("deletionCount")) as? Number)?.toInt() ?: 0
            Log.i(TAG, "typed: whole=${whole?.length} insert=${insert?.length} delete=$delete") // sizes only
            val old = Typing.text
            // Local fix: the whole text, when the phone sends it, is what the field holds; the insertion
            // and deletion that come with it are already in it. Adding them on top typed a paste, or a
            // stroke, twice. Without the whole text, the field is edited from what it held.
            var t = whole?.let { Typing.typeable(it.replace("\n", "")) } ?: run {
                var x = old
                if (delete > 0) x = x.dropLast(delete.coerceAtMost(x.length))
                if (insert != null) x += Typing.typeable(insert.replace("\n", ""))
                x
            }
            t = t.take(MAX_TEXT)
            Typing.text = t
            val keep = old.commonPrefixWith(t).length
            if (t != old) Keys.edit(old.length - keep, t.substring(keep))
            if (insert?.contains('\n') == true) Keys.press(KeyEvent.KEYCODE_ENTER)
        }

        /** [state] 1 is down; 2 (0 from a watch) is up. */
        private fun button(code: Int?, state: Int?) {
            val key = BUTTONS[code] ?: return
            when (state) {
                1 -> {
                    if (held == key || repeating == key) return
                    release()
                    when (key) {
                        in HELD -> { held = key; Keys.down(key) }
                        in REPEATING -> {
                            repeating = key
                            Keys.press(key)
                            repeat = timer.scheduleAtFixedRate({ Keys.press(key) }, REPEAT_DELAY_MS, REPEAT_MS, TimeUnit.MILLISECONDS)
                        }
                        else -> Keys.press(key)
                    }
                }
                0, 2 -> if (held == key || repeating == key) release()
            }
        }

        /** Nothing stays down, and nothing keeps repeating, once the phone lets go or leaves. */
        private fun release() {
            repeat?.cancel(false)
            repeat = null
            repeating = null
            held?.let { Keys.up(it) }
            held = null
        }

        /** The touch pad: the focus moves as the finger travels, a step for every stretch of the pad crossed. A tap arrives as the OK button. */
        private fun touch(c: Map<*, *>) {
            val phase = Opack.num(c["_tPh"])?.toInt() ?: return
            val x = Opack.real(c["_cx"]) ?: 0.0
            val y = Opack.real(c["_cy"]) ?: 0.0
            if (phase == 1) { anchor = doubleArrayOf(x, y); stepped = false; swipe = Prefs(app).appleRemoteSwipe.toDouble(); return }
            val a = anchor
            if (phase == 4 || a == null) { anchor = null; return }
            if (phase != 2 && phase != 3) return
            for (i in 0 until 8) { // one report may cross several steps in a flick
                val dx = x - a[0]
                val dy = y - a[1]
                val share = if (stepped) swipe else swipe * FIRST_STEP
                if (Math.abs(dx) / padW >= Math.abs(dy) / padH) {
                    val step = padW * share
                    if (Math.abs(dx) < step) break
                    Keys.press(if (dx > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)
                    a[0] += if (dx > 0) step else -step
                    a[1] = y
                } else {
                    val step = padH * share
                    if (Math.abs(dy) < step) break
                    Keys.press(if (dy > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP)
                    a[1] += if (dy > 0) step else -step
                    a[0] = x
                }
                stepped = true
            }
        }
    }

    // ---- The pairing code on the TV ----

    private var codeToast: Toast? = null
    private var codeLeft = 0
    private var codeText = ""
    private val codeTick = object : Runnable {
        override fun run() {
            if (codeLeft-- <= 0) return
            val pad = app.dp(22)
            val box = LinearLayout(app).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(pad * 2, pad, pad * 2, pad)
                background = GradientDrawable().apply { setColor(Color.argb(235, 20, 22, 28)); cornerRadius = app.dp(26).toFloat() }
                addView(app.text(17f, Color.argb(220, 255, 255, 255), weight = 500).apply { text = "Apple TV Remote code" })
                addView(app.text(54f, weight = 300).apply { text = codeText; letterSpacing = 0.3f }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = app.dp(6) })
            }
            codeToast = Toast(app).apply {
                view = box
                duration = Toast.LENGTH_LONG
                setGravity(Gravity.CENTER, 0, 0)
                show()
            }
            main.postDelayed(this, 3300)
        }
    }

    /** Shown over whatever is on screen, for as long as the phone waits for it (half a minute at most). */
    private fun showCode(code: String) = main.post {
        hideNow()
        codeText = code
        codeLeft = 9
        codeTick.run()
    }

    private fun hideCode() = main.post { hideNow() }

    private fun hideNow() {
        codeLeft = 0
        main.removeCallbacks(codeTick)
        codeToast?.cancel()
        codeToast = null
    }

    // ---- Keys ----

    /**
     * The phone's keyboard for the TV's text fields. While a phone's remote is connected the
     * helper is asked once a second whether the TV's keyboard is on screen ([KeyHelper], "ime");
     * when it comes up the phone is told a text field opened, and shows its keyboard.
     */
    private object Typing {
        private val sessions = java.util.concurrent.CopyOnWriteArraySet<Session>()
        private var poll: ScheduledFuture<*>? = null
        private val id = ByteArray(16).also { random.nextBytes(it) }
        private val keymap by lazy { android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD) }
        @Volatile var shown = false
            private set

        /**
         * What the phones' keyboards have typed into the TV's text field so far, as the TV took it.
         * One for the TV (local fix: it was one per phone connection, so a phone connected twice, as
         * the Control Center remote and the Remote app can be, edited the field from two histories).
         */
        @Volatile var text = ""

        /** A phone's remote wants to hear of text fields. The keyboard's state is read first, so its answer is true now. */
        fun join(s: Session) {
            Keys.keyboardNow()?.let { update(it) }
            synchronized(this) {
                sessions.add(s)
                if (poll == null) poll = timer.scheduleWithFixedDelay({ Keys.keyboard { update(it) } }, 1000, 1000, TimeUnit.MILLISECONDS)
            }
        }

        @Synchronized
        fun leave(s: Session) {
            sessions.remove(s)
            if (sessions.isEmpty()) { poll?.cancel(false); poll = null }
        }

        @Synchronized
        private fun update(on: Boolean) {
            if (on == shown) return
            shown = on
            Log.i(TAG, "the TV's keyboard is ${if (on) "up" else "down"}; ${sessions.size} phone(s) listening")
            sessions.forEach { it.keyboard(on) }
        }

        /** The text field as the phone is told of it: a keyed archive with the session and the text before the cursor. */
        fun field(text: String): ByteArray = Bplist.write(linkedMapOf(
            "\$top" to linkedMapOf("sessionUUID" to Bplist.Uid(1), "documentState" to Bplist.Uid(2)),
            "\$objects" to listOf("\$null", id, mapOf("docSt" to Bplist.Uid(3)), mapOf("contextBeforeInput" to Bplist.Uid(4)), text)))

        /** [s] as the TV's keys can type it: an accented letter becomes its plain one, anything else no key gives is left out. */
        fun typeable(s: String): String = buildString {
            for (ch in s) {
                if (keymap.getEvents(charArrayOf(ch)) != null) { append(ch); continue }
                val plain = java.text.Normalizer.normalize(ch.toString(), java.text.Normalizer.Form.NFD).firstOrNull() ?: continue
                if (plain != ch && keymap.getEvents(charArrayOf(plain)) != null) append(plain)
            }
        }
    }

    private object Keys {
        private val queue = Executors.newSingleThreadExecutor()
        private val instrumentation by lazy { Instrumentation() }
        private var sock: Socket? = null
        private var reader: BufferedReader? = null
        private var retryAt = 0L
        private var startAt = 0L
        @Volatile var linked = false
            private set

        fun press(code: Int) = send("press", code)
        fun down(code: Int) = send("down", code)
        fun up(code: Int) = send("up", code)

        /** [delete] presses of Delete, then [add] typed, into the text field in front. The helper only: an app cannot type into another. */
        fun edit(delete: Int, add: String) = queue.execute {
            runCatching { ask("edit $delete ${android.util.Base64.encodeToString(add.toByteArray(), android.util.Base64.NO_WRAP)}") }
        }

        /** Asks the helper whether the TV's keyboard is on screen; without the helper, it is taken as not. */
        fun keyboard(then: (Boolean) -> Unit) = queue.execute { runCatching { then(ask("ime") == "OK 1") } }

        /** The same, waited for (briefly); null when the answer did not come in time. */
        fun keyboardNow(): Boolean? = runCatching { queue.submit<Boolean> { ask("ime") == "OK 1" }.get(1500, TimeUnit.MILLISECONDS) }.getOrNull()

        private fun send(verb: String, code: Int) = queue.execute {
            try {
                // A receiver set up to take the volume gets it; otherwise it is an Android key like the rest.
                if (verb == "press" && Receiver.volume(app, code)) return@execute
                // Home is this launcher: the key itself would open the TV's own home screen.
                if (code == KeyEvent.KEYCODE_HOME) { inApp(verb, code); return@execute }
                if (!viaHelper("$verb $code")) inApp(verb, code)
            } catch (t: Throwable) {
                Log.w(TAG, "key $code not pressed: $t")
            }
        }

        private fun viaHelper(cmd: String): Boolean = ask(cmd) != null

        /** The helper's answer to [cmd], or null without the helper. */
        private fun ask(cmd: String): String? {
            for (attempt in 0..1) {
                val s = sock ?: connect() ?: return null
                try {
                    s.getOutputStream().apply { write("$cmd\n".toByteArray()); flush() }
                    reader?.readLine()?.let { return it }
                } catch (e: IOException) {
                    // Gone (the TV's shell was restarted): once more on a new connection.
                }
                close()
            }
            return null
        }

        private fun connect(): Socket? {
            val now = SystemClock.elapsedRealtime()
            if (now < retryAt) return null
            val token = Prefs(app).remoteKeyToken
            try {
                if (token.length < 32) throw IOException("no token")
                val s = Socket()
                s.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), HELPER_PORT), 300)
                s.tcpNoDelay = true
                s.soTimeout = 1500
                s.getOutputStream().apply { write("auth $token\n".toByteArray()); flush() }
                val r = BufferedReader(InputStreamReader(s.getInputStream()))
                if (r.readLine() != "OK") { s.close(); throw IOException("refused") }
                sock = s; reader = r; linked = true
                return s
            } catch (e: IOException) {
                retryAt = now + 3000
                linked = false
                // Allowed to use the TV's debug shell (the owner said so on the TV): the helper is started there.
                if (Prefs(app).adbAuthorized && now >= startAt) {
                    startAt = now + 60_000
                    LocalAdb.shellAsync(app, helperCommand(app))
                }
                return null
            }
        }

        private fun close() {
            runCatching { sock?.close() }
            sock = null; reader = null; linked = false
        }

        /** Without the helper: into canvasOS's own screens. Home, always: by opening them. */
        private fun inApp(verb: String, code: Int) {
            if (code == KeyEvent.KEYCODE_HOME) {
                if (verb != "up") main.post {
                    app.startActivity(Intent(app, HomeActivity::class.java).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                }
                return
            }
            if (Foreground.activity == null) return
            val now = SystemClock.uptimeMillis()
            if (verb != "up") instrumentation.sendKeySync(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
            if (verb != "down") instrumentation.sendKeySync(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
        }
    }

    // ---- Small tools ----

    private fun tlvRead(d: ByteArray): Map<Int, ByteArray> {
        val out = LinkedHashMap<Int, ByteArray>()
        var p = 0
        while (p + 2 <= d.size) {
            val tag = d[p].toInt() and 0xFF
            val len = d[p + 1].toInt() and 0xFF
            if (p + 2 + len > d.size) break
            val v = d.copyOfRange(p + 2, p + 2 + len)
            out[tag] = out[tag]?.plus(v) ?: v // a value over 255 bytes comes in pieces
            p += 2 + len
        }
        return out
    }

    private fun tlvWrite(vararg items: Pair<Int, ByteArray>): ByteArray {
        val o = java.io.ByteArrayOutputStream()
        for ((tag, v) in items) {
            var p = 0
            do {
                val n = minOf(255, v.size - p)
                o.write(tag); o.write(n); o.write(v, p, n)
                p += n
            } while (p < v.size)
        }
        return o.toByteArray()
    }

    private fun chacha(mode: Int, key: ByteArray, nonce: ByteArray, data: ByteArray, aad: ByteArray?): ByteArray {
        val c = Cipher.getInstance("ChaCha20/Poly1305/NoPadding")
        c.init(mode, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
        if (aad != null) c.updateAAD(aad)
        return c.doFinal(data)
    }

    /** A frame's nonce: its number in its direction, twelve bytes, low byte first. */
    private fun counter(n: Long) = ByteArray(12).also { for (i in 0 until 8) it[i] = (n ushr (8 * i)).toByte() }

    /** A pairing message's nonce: its eight-letter name after four zero bytes. */
    private fun label(s: String) = ByteArray(4) + s.toByteArray()

    /** HKDF-SHA512 to 32 bytes. */
    private fun hkdf(salt: String, info: String, secret: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(64) else salt.toByteArray(), "HmacSHA512"))
        val prk = mac.doFinal(secret)
        mac.init(SecretKeySpec(prk, "HmacSHA512"))
        mac.update(info.toByteArray())
        mac.update(1)
        return mac.doFinal().copyOf(32)
    }

    private fun verified(publicKey: ByteArray, msg: ByteArray, signature: ByteArray): Boolean = runCatching {
        Ed25519Signer().apply { init(false, Ed25519PublicKeyParameters(publicKey, 0)); update(msg, 0, msg.size) }.verifySignature(signature)
    }.getOrDefault(false)

    private fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
}

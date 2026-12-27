package com.getisolated.canvasos

import android.app.Activity
import android.app.Application
import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.Window

/**
 * Local addition (not upstream canvasOS): soft navigation sounds on canvasOS's own screens.
 * A tick when the focus moves, a rising tone on select, a falling one on Back. The three sounds
 * in res/raw are the Navigate, Click and Back files of the Kodi add-on resource.uisounds.appletv 0.0.2.
 *
 * Android would play the firmware's own click for the same actions, so both are kept off here:
 * arrow keys the views did not use are turned into a focus move in [Keys] (ViewRootImpl would do
 * the same and add its sound), and the focused view's click sound is switched off before a select.
 * Off with `--ez ui_sounds false` ([ConfigReceiver]).
 */
object UiSounds {
    private const val MOVE = 0
    private const val SELECT = 1
    private const val BACK = 2
    private const val VOLUME = 0.8f

    private var pool: SoundPool? = null
    private val ids = IntArray(3)
    @Volatile private var enabled = true

    fun install(app: Application) {
        enabled = Prefs(app).uiSounds
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, state: Bundle?) {
                load(a.applicationContext)
                val w = a.window
                w.callback = Keys(w, w.callback)
            }
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) { enabled = Prefs(a).uiSounds }
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, out: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }

    fun setEnabled(on: Boolean) { enabled = on }

    private fun load(ctx: Context) {
        if (pool != null) return
        val p = SoundPool.Builder().setMaxStreams(3).setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        ).build()
        ids[MOVE] = p.load(ctx, R.raw.ui_move, 1)
        ids[SELECT] = p.load(ctx, R.raw.ui_select, 1)
        ids[BACK] = p.load(ctx, R.raw.ui_back, 1)
        pool = p
    }

    private fun play(which: Int) {
        if (enabled) pool?.play(ids[which], VOLUME, VOLUME, 1, 0, 1f)
    }

    private class Keys(private val window: Window, private val next: Window.Callback) : Window.Callback by next {
        override fun dispatchKeyEvent(e: KeyEvent): Boolean {
            if (!enabled || e.action != KeyEvent.ACTION_DOWN) return next.dispatchKeyEvent(e)
            val direction = when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
                KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
                KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
                KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
                else -> 0
            }
            val select = e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER ||
                e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            val before = window.decorView.findFocus()
            if (select) before?.isSoundEffectsEnabled = false

            var handled = next.dispatchKeyEvent(e)
            if (direction != 0) {
                if (!handled && before != null && before.isAttachedToWindow) {
                    val to = before.focusSearch(direction)
                    if (to != null && to !== before && to.requestFocus(direction)) handled = true
                }
                if (window.decorView.findFocus() !== before) play(MOVE)
            } else if (e.repeatCount == 0) {
                if (select) play(SELECT) else if (e.keyCode == KeyEvent.KEYCODE_BACK) play(BACK)
            }
            return handled
        }
    }
}

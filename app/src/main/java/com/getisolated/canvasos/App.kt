package com.getisolated.canvasos

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        UiSounds.install(this)   // local addition: navigation sounds
        AppleRemote.start(this)  // local addition: the iPhone's Apple TV Remote
    }
}

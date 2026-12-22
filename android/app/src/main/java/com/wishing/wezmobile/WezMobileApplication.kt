package com.wishing.wezmobile

import android.app.Application

class WezMobileApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Intentionally avoid DynamicColors so the Tactical Obsidian Terminal
        // palette is never overridden by light or pastel wallpaper colors.
    }
}

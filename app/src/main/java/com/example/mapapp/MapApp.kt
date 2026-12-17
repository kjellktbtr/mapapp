package com.example.mapapp

import android.app.Application
import android.os.Build

/**
 * Application class: initialises the on-device diagnostics log before any activity runs and
 * records uncaught crashes so they can be inspected after a restart.
 */
class MapApp : Application() {

    override fun onCreate() {
        super.onCreate()
        Diag.init(this)

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                Diag.e("CRASH", "uncaught exception in ${thread.name}", error)
            } catch (_: Throwable) {
                // never mask the original crash
            }
            previous?.uncaughtException(thread, error)
        }

        try {
            Diag.i("App", "start ${BuildInfo.detail(this)} " +
                          "device=${Build.MODEL} sdk=${Build.VERSION.SDK_INT}")
        } catch (_: Throwable) {}
    }
}

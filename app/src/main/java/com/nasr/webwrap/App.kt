package com.nasr.webwrap

import android.app.Application
import java.io.File

/** Keeps the last crash in a file so the app can show it on the next open (there is no other way to see it on the phone). */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                File(filesDir, "crash.txt").writeText(
                    "Version ${BuildConfig.VERSION_NAME} · ${java.util.Date()} · thread ${t.name}\n\n" + e.stackTraceToString().take(4000))
            }
            previous?.uncaughtException(t, e)
        }
    }
}

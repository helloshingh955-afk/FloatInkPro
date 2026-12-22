package com.floatink.pro

import android.app.Application
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Date

class FloatInkApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val text = "${Date()} [${thread.name}]\n$sw\n"
                val capped = if (text.length > 24000) text.take(24000) else text
                File(filesDir, "last_crash.txt").writeText(capped)
            } catch (_: Throwable) {
                // Ignore logging errors safely
            }
            prevHandler?.uncaughtException(thread, throwable)
        }
    }
}


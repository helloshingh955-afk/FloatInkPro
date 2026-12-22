package com.floatink.pro

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast

class MainActivity : Activity() {

    private var waitingOverlayPermission = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT <= 28 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (needed.isNotEmpty()) {
            try {
                requestPermissions(needed.toTypedArray(), 10)
            } catch (_: Throwable) {}
        }

        checkAndLaunch()
    }

    override fun onResume() {
        super.onResume()
        if (waitingOverlayPermission) {
            waitingOverlayPermission = false
            checkAndLaunch()
        }
    }

    private fun checkAndLaunch() {
        if (!InkNative.isLoaded) {
            Toast.makeText(this, "Native engine load fail hua — APK dobara build karein", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        if (Settings.canDrawOverlays(this)) {
            val svc = Intent(this, FloatingInkService::class.java)
            try {
                startForegroundService(svc)
            } catch (_: Throwable) {
                try {
                    startService(svc)
                } catch (_: Throwable) {
                    Toast.makeText(this, "Service start nahi ho payi — permission check karein", Toast.LENGTH_LONG).show()
                }
            }
            finish()
        } else {
            waitingOverlayPermission = true
            Toast.makeText(this, "Display over other apps ON karke wapas aayein", Toast.LENGTH_LONG).show()
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Throwable) {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (_: Throwable) {
                    Toast.makeText(this, "Settings se Display over other apps ON karein", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }
    }
}


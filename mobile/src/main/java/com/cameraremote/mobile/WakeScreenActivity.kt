package com.cameraremote.mobile

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager

/**
 * Turns the screen on over the lock screen, then starts the wrapped camera intent. A
 * service can't wake the screen itself, and the camera app doesn't when it's launched
 * with the screen off.
 */
class WakeScreenActivity : Activity() {

    companion object {
        private const val TAG = "WakeScreenActivity"
        private const val EXTRA_TARGET = "target"

        fun wrap(context: Context, target: Intent): Intent =
            Intent(context, WakeScreenActivity::class.java)
                .putExtra(EXTRA_TARGET, target)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
    }

    private var launched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
    }

    override fun onResume() {
        super.onResume()
        if (launched) return
        launched = true
        @Suppress("DEPRECATION")
        val target = intent.getParcelableExtra<Intent>(EXTRA_TARGET)
        try {
            if (target != null) startActivity(target)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start camera after waking the screen", e)
        }
        finish()
        overridePendingTransition(0, 0)
    }
}

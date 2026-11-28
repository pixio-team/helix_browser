package com.helix.browser.security

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators
import androidx.preference.PreferenceManager
import com.helix.browser.billing.BillingManager
import com.helix.browser.ui.LockActivity

/**
 * App lock (Helix Plus): asks for the device biometric or screen lock when
 * the browser is opened, and again after it has been in the background for
 * longer than [GRACE_MS].
 */
object AppLock {

    const val AUTHENTICATORS = Authenticators.BIOMETRIC_WEAK or Authenticators.DEVICE_CREDENTIAL

    private const val KEY_ENABLED = "app_lock_enabled"
    private const val GRACE_MS = 15_000L

    private var startedActivities = 0
    private var unlocked = false
    private var backgroundedAt = 0L

    /** True when the user switched it on and still has Helix Plus. */
    fun isEnabled(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context).getBoolean(KEY_ENABLED, false) &&
            BillingManager.getInstance(context).isPremium.value

    fun setEnabled(context: Context, enabled: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        // Turning it on from inside the app must not lock the user out at once.
        if (enabled) unlocked = true
    }

    /** False when the device has neither a biometric nor a screen lock set up. */
    fun canAuthenticate(context: Context): Boolean =
        BiometricManager.from(context).canAuthenticate(AUTHENTICATORS) == BiometricManager.BIOMETRIC_SUCCESS

    fun onActivityStarted(activity: Activity) {
        if (startedActivities++ == 0 && backgroundedAt != 0L &&
            SystemClock.elapsedRealtime() - backgroundedAt > GRACE_MS) {
            unlocked = false
        }
        if (!unlocked && isEnabled(activity)) {
            if (canAuthenticate(activity)) {
                activity.startActivity(Intent(activity, LockActivity::class.java))
            } else {
                // The screen lock was removed after enabling: nothing can
                // unlock us, so fail open rather than brick the browser.
                unlocked = true
            }
        }
    }

    fun onActivityStopped() {
        if (--startedActivities <= 0) {
            startedActivities = 0
            backgroundedAt = SystemClock.elapsedRealtime()
        }
    }

    fun onUnlocked() {
        unlocked = true
    }
}

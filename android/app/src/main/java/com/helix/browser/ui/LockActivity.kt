package com.helix.browser.ui

import android.os.Bundle
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import com.helix.browser.R
import com.helix.browser.security.AppLock

/**
 * Covers the browser until the user authenticates. Deliberately not a
 * [BaseActivity]: it must not count towards, or be re-triggered by, [AppLock].
 */
class LockActivity : AppCompatActivity() {

    private var prompting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_lock)
        findViewById<android.view.View>(R.id.btnUnlock).setOnClickListener { authenticate() }
        // Back must not reveal the tabs underneath; leave the app instead.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                moveTaskToBack(true)
            }
        })
    }

    // Prompt once automatically. Not from onResume: the device-credential
    // screen pauses and resumes this activity, so cancelling there would
    // immediately re-open the prompt and trap the user.
    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        if (savedInstanceState == null) authenticate()
    }

    private fun authenticate() {
        if (prompting) return
        prompting = true
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    prompting = false
                    AppLock.onUnlocked()
                    finish()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    // Cancelled or locked out: stay on this screen; the
                    // Unlock button starts another attempt.
                    prompting = false
                }
            })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.app_lock_prompt_title))
            .setAllowedAuthenticators(AppLock.AUTHENTICATORS)
            .build()
        prompt.authenticate(info)
    }
}

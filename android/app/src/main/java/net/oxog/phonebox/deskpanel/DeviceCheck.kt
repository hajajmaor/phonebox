package net.oxog.phonebox.deskpanel

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.widget.Toast

/**
 * The system's own check that the phone's owner is holding it: fingerprint or face, or the screen lock's PIN, pattern or
 * password. Used by [ActionLock] before actions on the computer, and to turn that lock off.
 */
object DeviceCheck {
    const val REQUEST = 4711
    private var answer: ((Boolean) -> Unit)? = null

    /** Whether the phone has a screen lock to check against. */
    fun available(context: Context): Boolean =
        (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardSecure

    /**
     * Shows the check on the main thread and calls [done] with the result, once. Without a screen lock there is nothing to
     * check against: the answer is no, and the phone says why. On Android 9 and older the activity must hand its
     * onActivityResult to [onActivityResult].
     */
    fun ask(activity: Activity, done: (Boolean) -> Unit) {
        val keyguard = activity.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!keyguard.isKeyguardSecure) {
            Toast.makeText(activity, R.string.action_lock_no_lock, Toast.LENGTH_LONG).show()
            done(false)
            return
        }
        val title = activity.getString(R.string.action_lock_title)
        val subtitle = activity.getString(R.string.action_lock_subtitle)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val callback = object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = done(true)
                // cancelled, locked out, no hardware: the prompt is gone (a single failed try keeps it open)
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = done(false)
            }
            val builder = BiometricPrompt.Builder(activity).setTitle(title).setSubtitle(subtitle)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            else @Suppress("DEPRECATION") builder.setDeviceCredentialAllowed(true)
            builder.build().authenticate(CancellationSignal(), activity.mainExecutor, callback)
        } else {
            // the system's confirm-credential screen, which offers the fingerprint where the lock screen does
            @Suppress("DEPRECATION") val intent = keyguard.createConfirmDeviceCredentialIntent(title, subtitle)
            if (intent == null) { done(false); return }
            answer?.invoke(false)
            answer = done
            activity.startActivityForResult(intent, REQUEST)
        }
    }

    /** The answer of the confirm-credential screen (Android 9 and older); true when the request was this check's. */
    fun onActivityResult(requestCode: Int, resultCode: Int): Boolean {
        if (requestCode != REQUEST) return false
        val pending = answer
        answer = null
        pending?.invoke(resultCode == Activity.RESULT_OK)
        return true
    }
}

package me.capcom.smsgateway.modules.receiver

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import me.capcom.smsgateway.MainActivity

/**
 * Stub activity for SMS/MMS compose intents (SENDTO with sms/mms schemes).
 * Required to qualify as a default SMS app on Android 4.4+.
 * Redirects to the main activity since this app is a gateway, not a messaging UI.
 */
class ComposeSmsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Redirect to main activity
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}

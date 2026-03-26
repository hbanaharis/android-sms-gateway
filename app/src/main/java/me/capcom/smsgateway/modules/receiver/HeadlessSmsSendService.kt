package me.capcom.smsgateway.modules.receiver

import android.app.IntentService
import android.content.Intent
import android.util.Log

/**
 * Stub service for RESPOND_VIA_MESSAGE intent.
 * Required to qualify as a default SMS app on Android 4.4+.
 * This handles the "respond via message" quick action from incoming call screens.
 */
class HeadlessSmsSendService : IntentService("HeadlessSmsSendService") {
    override fun onHandleIntent(intent: Intent?) {
        Log.d("HeadlessSmsSendService", "Respond via message requested (not implemented)")
    }
}

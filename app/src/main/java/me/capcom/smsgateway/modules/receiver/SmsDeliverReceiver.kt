package me.capcom.smsgateway.modules.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log

/**
 * Receives SMS_DELIVER_ACTION — only sent to the default SMS app.
 * Delegates to the existing MessagesReceiver for processing.
 * Required to qualify as a default SMS app on Android 4.4+.
 */
class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        Log.d("SmsDeliverReceiver", "SMS_DELIVER received, delegating to MessagesReceiver")

        // Re-broadcast as SMS_RECEIVED so our existing handler picks it up
        val forwardIntent = Intent(intent).apply {
            action = Telephony.Sms.Intents.SMS_RECEIVED_ACTION
        }
        MessagesReceiver.INSTANCE.onReceive(context, forwardIntent)
    }
}

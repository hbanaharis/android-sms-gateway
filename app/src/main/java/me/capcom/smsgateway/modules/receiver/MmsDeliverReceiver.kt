package me.capcom.smsgateway.modules.receiver

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.SmsManager
import android.util.Log
import androidx.core.content.FileProvider
import me.capcom.smsgateway.modules.logs.LogsService
import me.capcom.smsgateway.modules.logs.db.LogEntry
import me.capcom.smsgateway.modules.receiver.parsers.MMSParser
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.File

/**
 * Receives WAP_PUSH_DELIVER_ACTION — only sent to the default SMS app.
 * Downloads the MMS content from the carrier MMSC using SmsManager.
 * Once downloaded, Android stores it in content://mms/ and the
 * MmsContentObserver will detect it and emit the mms:downloaded webhook.
 */
class MmsDeliverReceiver : BroadcastReceiver(), KoinComponent {
    private val logsService: LogsService by inject()
    private val mmsContentObserver: MmsContentObserver by inject()

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION) return

        val contentType = intent.type
        if (contentType != "application/vnd.wap.mms-message") return

        Log.d(TAG, "WAP_PUSH_DELIVER received")

        try {
            val bundle = intent.extras ?: return
            val pdu = bundle.getByteArray("data") ?: bundle.getByteArray("pdu") ?: return

            val mmsNotification = MMSParser.parseMNotificationInd(pdu)
            val contentLocation = mmsNotification.contentLocation

            logsService.insert(
                LogEntry.Priority.INFO,
                "receiver",
                "WAP_PUSH_DELIVER: from=${mmsNotification.from}, contentLocation=$contentLocation, size=${mmsNotification.messageSize}",
                null
            )

            // Tell content observer to watch for MMS from this sender
            val sender = mmsNotification.from.substringBefore('/')
            mmsContentObserver.expectMms(sender)

            if (contentLocation != null) {
                downloadMms(context, contentLocation, mmsNotification.transactionId)
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error in MmsDeliverReceiver", e)
            logsService.insert(
                LogEntry.Priority.ERROR,
                "receiver",
                "MmsDeliverReceiver error: ${e.message}",
                null
            )
        }
    }

    private fun downloadMms(context: Context, contentLocation: String, transactionId: String) {
        try {
            val mmsFile = File(context.cacheDir, "mms_download_$transactionId.dat")
            if (mmsFile.exists()) mmsFile.delete()
            mmsFile.createNewFile()

            // Use FileProvider content:// URI — required on Android 7+ for cross-process file access
            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                mmsFile
            )

            val downloadedIntent = PendingIntent.getBroadcast(
                context,
                transactionId.hashCode(),
                Intent("me.capcom.smsgateway.MMS_DOWNLOADED").apply {
                    putExtra("transactionId", transactionId)
                    setPackage(context.packageName)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            // Grant write permission to the system MMS service
            context.grantUriPermission(
                "com.android.mms.service",
                contentUri,
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )

            SmsManager.getDefault().downloadMultimediaMessage(
                context,
                contentLocation,
                contentUri,
                null,
                downloadedIntent
            )

            logsService.insert(
                LogEntry.Priority.INFO,
                "receiver",
                "MMS download initiated for tr=$transactionId from $contentLocation",
                null
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initiate MMS download", e)
            logsService.insert(
                LogEntry.Priority.ERROR,
                "receiver",
                "MMS download failed: ${e.message}",
                null
            )
        }
    }

    companion object {
        private const val TAG = "MmsDeliverReceiver"
    }
}

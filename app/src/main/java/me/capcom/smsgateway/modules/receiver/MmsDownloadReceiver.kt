package me.capcom.smsgateway.modules.receiver

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import me.capcom.smsgateway.modules.logs.LogsService
import me.capcom.smsgateway.modules.logs.db.LogEntry
import me.capcom.smsgateway.modules.receiver.data.InboxMessage
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Receives the result of SmsManager.downloadMultimediaMessage().
 * On success, reads MMS content from the content provider and triggers the webhook.
 */
class MmsDownloadReceiver : BroadcastReceiver(), KoinComponent {
    private val logsService: LogsService by inject()
    private val receiverSvc: ReceiverService by inject()

    override fun onReceive(context: Context, intent: Intent) {
        val transactionId = intent.getStringExtra("transactionId") ?: "unknown"
        val resultCode = resultCode

        if (resultCode != Activity.RESULT_OK) {
            val msg = "MMS download failed with result code $resultCode (tr=$transactionId)"
            Log.e(TAG, msg)
            logsService.insert(LogEntry.Priority.ERROR, "receiver", msg, null)
            return
        }

        Log.d(TAG, "MMS download completed for tr=$transactionId")
        logsService.insert(
            LogEntry.Priority.INFO, "receiver",
            "MMS download completed successfully (tr=$transactionId)",
            null
        )

        // Read the downloaded MMS from the content provider and emit webhook
        try {
            // Match by transaction ID only — no fallback to "latest" which causes same-image bug.
            // If transactionId matching fails, MmsContentObserver handles it via watermark/sender path.
            val mmsId = findMmsByTransactionId(context, transactionId)
            if (mmsId == null) {
                logsService.insert(
                    LogEntry.Priority.INFO, "receiver",
                    "MMS downloaded but no transactionId match — deferring to MmsContentObserver (tr=$transactionId)",
                    null
                )
                return
            }

            val message = MmsContentReader.read(context, mmsId)
            if (message == null) {
                logsService.insert(
                    LogEntry.Priority.WARN, "receiver",
                    "MMS downloaded but could not read content (id=$mmsId, tr=$transactionId)",
                    null
                )
                return
            }

            val attachmentCount = message.attachments.size
            logsService.insert(
                LogEntry.Priority.INFO, "receiver",
                "MMS content read: id=$mmsId, sender=${message.sender}, attachments=$attachmentCount, body=${message.body?.length ?: 0} chars (tr=$transactionId)",
                null
            )

            receiverSvc.process(
                context,
                InboxMessage.MMS(
                    mmsId.toString(),
                    message.body,
                    message.subject,
                    message.attachments.map {
                        InboxMessage.MMS.Attachment(
                            it.partId,
                            it.contentType,
                            it.name,
                            it.size,
                            it.data
                        )
                    },
                    message.sender,
                    message.date,
                    message.subscriptionId
                )
            )

            logsService.insert(
                LogEntry.Priority.INFO, "receiver",
                "MMS webhook emitted with $attachmentCount attachments (tr=$transactionId)",
                null
            )

        } catch (e: Exception) {
            Log.e(TAG, "Failed to process downloaded MMS", e)
            logsService.insert(
                LogEntry.Priority.ERROR, "receiver",
                "Failed to read/emit downloaded MMS: ${e.message} (tr=$transactionId)",
                null
            )
        }
    }

    /**
     * Find an inbox MMS by its transaction ID (tr column).
     * This is the reliable way to match — the transactionId from the WAP_PUSH
     * notification PDU matches the tr column in content://mms.
     */
    private fun findMmsByTransactionId(context: Context, transactionId: String): Long? {
        val cursor = context.contentResolver.query(
            Uri.parse("content://mms"),
            arrayOf("_id"),
            "tr = ? AND msg_box = 1",
            arrayOf(transactionId),
            "_id DESC LIMIT 1"
        ) ?: return null

        return cursor.use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                Log.d(TAG, "Found MMS by transactionId=$transactionId -> _id=$id")
                logsService.insert(
                    LogEntry.Priority.INFO, "receiver",
                    "Matched MMS by transactionId=$transactionId -> _id=$id",
                    null
                )
                id
            } else {
                Log.d(TAG, "No MMS found for transactionId=$transactionId, falling back to latest")
                null
            }
        }
    }

    companion object {
        private const val TAG = "MmsDownloadReceiver"
    }
}

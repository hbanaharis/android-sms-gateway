package me.capcom.smsgateway.modules.receiver

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import me.capcom.smsgateway.modules.logs.LogsService
import me.capcom.smsgateway.modules.logs.db.LogEntry
import me.capcom.smsgateway.modules.receiver.data.InboxMessage
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class MmsContentObserver : KoinComponent {
    private val context: Context by inject()
    private val storage: StateStorage by inject()
    private val receiverSvc: ReceiverService by inject()
    private val logsService: LogsService by inject()

    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var observer: ContentObserver? = null

    // Pending MMS lookups: sender phone (last 9 digits) + wall-clock time added
    private data class PendingMms(
        val sender: String,
        val addedAt: Long = System.currentTimeMillis()
    )

    private val pendingLookups = mutableListOf<PendingMms>()

    // Track processed MMS IDs to avoid duplicate webhooks
    private val processedIds = mutableSetOf<Long>()

    /**
     * Called by MmsReceiver or MmsDeliverReceiver when a WAP_PUSH notification
     * arrives. Tells the observer to watch for an MMS from this sender.
     *
     * After adding the lookup, immediately polls content://mms (in case the
     * MMS was already downloaded before this call) and schedules retries
     * at 2s, 5s, 10s, 20s in case onChange() is coalesced or delayed.
     */
    fun expectMms(sender: String) {
        val normalized = normalizePhone(sender)
        synchronized(pendingLookups) {
            pendingLookups.add(PendingMms(normalized))
            // Expire entries older than 5 minutes
            val cutoff = System.currentTimeMillis() - 5 * 60 * 1000
            pendingLookups.removeAll { it.addedAt < cutoff }
        }

        Log.d(TAG, "Expecting MMS from $normalized")
        logsService.insert(
            LogEntry.Priority.INFO, MODULE_NAME,
            "Expecting MMS from $sender (normalized: $normalized)",
            null
        )

        // Immediate poll + scheduled retries on the observer thread
        val h = handler ?: return
        h.post { processNewMessages() }
        h.postDelayed({ processNewMessages() }, 2_000)
        h.postDelayed({ processNewMessages() }, 5_000)
        h.postDelayed({ processNewMessages() }, 10_000)
        h.postDelayed({ processNewMessages() }, 20_000)
    }

    fun start() {
        if (observer != null) {
            return
        }

        // Diagnostic: dump ALL MMS entries on startup
        dumpAllMms()

        // Initialize watermark to current max ID if not set (for fallback path)
        if (storage.mmsLastProcessedID == 0L) {
            storage.mmsLastProcessedID = queryMaxMmsId()
        }

        val thread = HandlerThread("MmsContentObserver").apply { start() }
        handlerThread = thread
        handler = Handler(thread.looper)

        val obs = object : ContentObserver(handler!!) {
            override fun onChange(selfChange: Boolean) {
                super.onChange(selfChange)
                processNewMessages()
            }
        }
        observer = obs

        context.contentResolver.registerContentObserver(
            Uri.parse("content://mms"),
            true,
            obs
        )

        Log.d(TAG, "MmsContentObserver started, watermark=${storage.mmsLastProcessedID}")
    }

    fun stop() {
        handler?.removeCallbacksAndMessages(null)
        observer?.let { context.contentResolver.unregisterContentObserver(it) }
        observer = null
        handler = null
        handlerThread?.quitSafely()
        handlerThread = null
    }

    private fun queryMaxMmsId(): Long {
        val cursor = context.contentResolver.query(
            Uri.parse("content://mms"),
            arrayOf("_id"),
            null, null,
            "_id DESC LIMIT 1"
        ) ?: return 0

        return cursor.use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0
        }
    }

    private fun processNewMessages() {
        // Diagnostic: dump all recent MMS entries
        dumpRecentMms()

        // --- Path 1: sender-matched processing (preferred) ---
        val hasPending = synchronized(pendingLookups) { pendingLookups.isNotEmpty() }
        if (hasPending) {
            processPendingLookups()
        }

        // --- Path 2: watermark fallback ---
        processWatermarkFallback()
    }

    /**
     * Diagnostic: log all MMS entries from the last hour to help debug same-image bug.
     */
    private fun dumpRecentMms() {
        try {
            val oneHourAgo = (System.currentTimeMillis() / 1000) - 3600
            val cursor = context.contentResolver.query(
                Uri.parse("content://mms"),
                arrayOf("_id", "date", "m_type", "msg_box"),
                "date > ?",
                arrayOf(oneHourAgo.toString()),
                "_id DESC"
            ) ?: return

            val entries = mutableListOf<String>()
            cursor.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val date = c.getLong(1)
                    val mType = c.getInt(2)
                    val msgBox = c.getInt(3)
                    val sender = getSender(id) ?: "no-sender"
                    val partCount = countParts(id)
                    entries.add("id=$id date=$date m_type=$mType msg_box=$msgBox sender=$sender parts=$partCount")
                }
            }

            if (entries.isNotEmpty()) {
                val msg = "Recent MMS dump (last 1h, ${entries.size} entries):\n${entries.joinToString("\n")}"
                Log.d(TAG, msg)
                logsService.insert(LogEntry.Priority.DEBUG, MODULE_NAME, msg, null)
            }
        } catch (e: Exception) {
            Log.e(TAG, "dumpRecentMms failed", e)
        }
    }

    private fun countParts(mmsId: Long): Int {
        return try {
            val cursor = context.contentResolver.query(
                Uri.parse("content://mms/$mmsId/part"),
                arrayOf("_id", "ct"),
                null, null, null
            )
            cursor?.use { c ->
                val parts = mutableListOf<String>()
                while (c.moveToNext()) {
                    parts.add("${c.getLong(0)}:${c.getString(1)}")
                }
                Log.d(TAG, "  MMS $mmsId parts: ${parts.joinToString(", ")}")
                parts.size
            } ?: 0
        } catch (e: Exception) { 0 }
    }

    /**
     * Path 1: Match new MMS entries against pending sender lookups.
     */
    private fun processPendingLookups() {
        val tenMinAgo = (System.currentTimeMillis() / 1000) - 600
        Log.d(TAG, "processPendingLookups: querying m_type=132, msg_box=1, date > $tenMinAgo")
        val cursor = context.contentResolver.query(
            Uri.parse("content://mms"),
            arrayOf("_id", "date"),
            "m_type = 132 AND msg_box = 1 AND date > ?",
            arrayOf(tenMinAgo.toString()),
            "_id DESC"
        ) ?: return

        cursor.use { c ->
            Log.d(TAG, "processPendingLookups: found ${c.count} candidate MMS entries")
            logsService.insert(LogEntry.Priority.DEBUG, MODULE_NAME,
                "Pending lookups query: ${c.count} candidates, tenMinAgo=$tenMinAgo", null)

            while (c.moveToNext()) {
                val mmsId = c.getLong(0)
                val date = c.getLong(1)

                val alreadyProcessed = synchronized(processedIds) { mmsId in processedIds }
                if (alreadyProcessed) {
                    Log.d(TAG, "  Skipping id=$mmsId (already processed)")
                    continue
                }

                val sender = getSender(mmsId)
                if (sender == null) {
                    Log.d(TAG, "  Skipping id=$mmsId date=$date (no sender)")
                    continue
                }
                val normalizedSender = normalizePhone(sender)

                val pendingList = synchronized(pendingLookups) { pendingLookups.toList() }
                Log.d(TAG, "  Candidate id=$mmsId date=$date sender=$sender norm=$normalizedSender pending=${pendingList.map{it.sender}}")

                val match = synchronized(pendingLookups) {
                    pendingLookups.find { p ->
                        normalizedSender.endsWith(p.sender) || p.sender.endsWith(normalizedSender)
                    }
                }

                if (match != null) {
                    Log.d(TAG, "MATCHED MMS id=$mmsId date=$date from $sender to pending ${match.sender}")
                    logsService.insert(
                        LogEntry.Priority.INFO, MODULE_NAME,
                        "Matched MMS id=$mmsId date=$date from $sender",
                        null
                    )
                    emitMms(mmsId)
                    synchronized(pendingLookups) {
                        pendingLookups.remove(match)
                    }
                }
            }
        }
    }

    /**
     * Path 2: Process any inbox MMS with _id above the persistent watermark.
     * This is the safety net — if MmsReceiver never fired (process killed,
     * WAP_PUSH not delivered), we still pick up MMS that Samsung Messages
     * downloaded into content://mms.
     */
    private fun processWatermarkFallback() {
        val mark = storage.mmsLastProcessedID
        val cursor = context.contentResolver.query(
            Uri.parse("content://mms"),
            arrayOf("_id"),
            "_id > ? AND m_type = 132 AND msg_box = 1",
            arrayOf(mark.toString()),
            "_id ASC"
        ) ?: return

        cursor.use { c ->
            while (c.moveToNext()) {
                val mmsId = c.getLong(0)

                val alreadyProcessed = synchronized(processedIds) { mmsId in processedIds }
                if (!alreadyProcessed) {
                    val sender = getSender(mmsId) ?: "unknown"
                    Log.d(TAG, "Watermark fallback: new MMS id=$mmsId from $sender (mark was $mark)")
                    logsService.insert(
                        LogEntry.Priority.INFO, MODULE_NAME,
                        "Watermark fallback: processing MMS id=$mmsId from $sender",
                        null
                    )
                    emitMms(mmsId)
                }

                // Always advance watermark, even if already processed via Path 1
                storage.mmsLastProcessedID = mmsId
            }
        }
    }

    /**
     * Read MMS content and emit webhook. Adds to processedIds on success.
     */
    private fun emitMms(mmsId: Long) {
        try {
            processMmsDownloaded(mmsId)
            synchronized(processedIds) {
                processedIds.add(mmsId)
                if (processedIds.size > 50) {
                    val oldest = processedIds.sorted().take(processedIds.size - 50)
                    processedIds.removeAll(oldest.toSet())
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed processing MMS id=$mmsId", e)
            logsService.insert(
                LogEntry.Priority.ERROR, MODULE_NAME,
                "Failed processing downloaded MMS (id=$mmsId): ${e.message}",
                mapOf("mmsId" to mmsId)
            )
        }
    }

    private fun getSender(mmsId: Long): String? {
        return context.contentResolver.query(
            Uri.parse("content://mms/$mmsId/addr"),
            arrayOf("address"),
            "type = 137",
            null, null
        )?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
        }
    }

    private fun processMmsDownloaded(mmsId: Long) {
        val message = MmsContentReader.read(context, mmsId) ?: return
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
    }

    private fun dumpAllMms() {
        try {
            val cursor = context.contentResolver.query(
                Uri.parse("content://mms"),
                arrayOf("_id", "date", "m_type", "msg_box"),
                null, null,
                "_id DESC LIMIT 20"
            ) ?: return

            val entries = mutableListOf<String>()
            cursor.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val date = c.getLong(1)
                    val mType = c.getInt(2)
                    val msgBox = c.getInt(3)
                    val sender = getSender(id) ?: "no-sender"
                    val partCount = countParts(id)
                    entries.add("id=$id date=$date m_type=$mType msg_box=$msgBox sender=$sender parts=$partCount")
                }
            }

            val msg = "ALL MMS dump on startup (${entries.size} entries):\n${entries.joinToString("\n")}"
            Log.d(TAG, msg)
            logsService.insert(LogEntry.Priority.INFO, MODULE_NAME, msg, null)
        } catch (e: Exception) {
            Log.e(TAG, "dumpAllMms failed", e)
        }
    }

    companion object {
        private const val TAG = "MmsContentObserver"

        /**
         * Normalize a phone number to its last 9 digits for comparison.
         * e.g. "+61499299282" -> "499299282"
         *      "0499299282"   -> "499299282"
         *      "+61499299282/TYPE=PLMN" -> "499299282"
         */
        fun normalizePhone(phone: String): String {
            return phone.substringBefore('/')
                .replace(Regex("[^0-9]"), "")
                .takeLast(9)
        }
    }
}

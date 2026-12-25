package org.groupmessenger.app

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.telephony.SmsManager
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Sends a whole group's messages one by one in the background, so it keeps going when the
 * screen turns off or you switch apps. Shows a "Sending 3 of 20" notification while it works.
 *
 * The job lives in a file (files/sendjob.json) that the page writes and reads, so progress is
 * never lost even if Android closes the app:
 *   { jobId, image?: "data:image/jpeg;base64,...", running, items: [{ rid, number, text, status, error }] }
 *   status: waiting | sending | sent | failed
 */
class SendService : Service() {

    companion object {
        private const val CHANNEL = "sending"
        private const val NOTE_ID = 7
        const val ACTION_STOP = "org.groupmessenger.app.STOP"

        /** Called (on the main thread) whenever progress changes, while the app is open. */
        @Volatile var listener: (() -> Unit)? = null
        @Volatile var stopRequested = false

        fun jobFile(ctx: Context) = File(ctx.filesDir, "sendjob.json")

        @Synchronized fun readJob(ctx: Context): JSONObject? = try {
            jobFile(ctx).takeIf { it.exists() }?.readText()?.let { JSONObject(it) }
        } catch (_: Exception) { null }

        @Synchronized fun writeJob(ctx: Context, job: JSONObject) {
            val tmp = File(ctx.filesDir, "sendjob.json.tmp")
            tmp.writeText(job.toString())
            tmp.renameTo(jobFile(ctx))
        }

        fun start(ctx: Context) {
            stopRequested = false
            ContextCompat.startForegroundService(ctx, Intent(ctx, SendService::class.java))
        }

        fun smsManager(ctx: Context): SmsManager =
            if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java)
            else @Suppress("DEPRECATION") SmsManager.getDefault()

        fun mmsError(code: Int) = when (code) {
            SmsManager.MMS_ERROR_NO_DATA_NETWORK -> "Picture texts need mobile data turned on"
            SmsManager.MMS_ERROR_UNABLE_CONNECT_MMS, SmsManager.MMS_ERROR_INVALID_APN -> "Couldn't reach the carrier's picture-message service"
            SmsManager.MMS_ERROR_HTTP_FAILURE -> "Carrier rejected the picture (it may be too big)"
            SmsManager.MMS_ERROR_RETRY -> "Carrier busy, try again"
            else -> "Picture text failed (code $code)"
        }

        /** A picture message (MMS "send request", OMA format): the flyer image, then the text. */
        fun buildMms(to: String, text: String, jpeg: ByteArray): ByteArray {
            fun uintvar(v: Int): ByteArray {
                var x = v
                val b = ArrayList<Int>()
                b.add(x and 0x7F); x = x ushr 7
                while (x > 0) { b.add((x and 0x7F) or 0x80); x = x ushr 7 }
                return b.reversed().map { it.toByte() }.toByteArray()
            }
            fun cstr(s: String) = s.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
            fun part(contentType: ByteArray, location: String, cid: String, data: ByteArray): ByteArray {
                val headers = ByteArrayOutputStream().apply {
                    write(contentType)
                    write(0x8E); write(cstr(location))              // Content-Location
                    write(0xC0); write(0x22); write(cstr("<$cid>")) // Content-ID
                }.toByteArray()
                return uintvar(headers.size) + uintvar(data.size) + headers + data
            }
            val out = ByteArrayOutputStream()
            out.write(0x8C); out.write(0x80)                       // Message-Type: m-send-req
            out.write(0x98); out.write(cstr("T" + java.lang.Long.toHexString(System.nanoTime()))) // Transaction-Id
            out.write(0x8D); out.write(0x92)                       // MMS-Version 1.2
            out.write(0x89); out.write(0x01); out.write(0x81)      // From: filled in by carrier
            out.write(0x97); out.write(cstr("$to/TYPE=PLMN"))      // To
            out.write(0x84); out.write(0xA3)                       // Content-Type: multipart/mixed
            out.write(uintvar(2))
            out.write(part(byteArrayOf(0x9E.toByte()), "flyer.jpg", "flyer", jpeg)) // image/jpeg
            out.write(part(byteArrayOf(0x03, 0x83.toByte(), 0x81.toByte(), 0xEA.toByte()), // text/plain; utf-8
                "text.txt", "text", text.toByteArray(Charsets.UTF_8)))
            return out.toByteArray()
        }
    }

    private lateinit var worker: HandlerThread
    private var wakeLock: PowerManager.WakeLock? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Sending messages", NotificationManager.IMPORTANCE_LOW)
            )
        }
        worker = HandlerThread("sender").apply { start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) stopRequested = true
        val job = readJob(this)
        val (done, total) = counts(job)
        ServiceCompat.startForeground(
            this, NOTE_ID, notification(done, total),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
        if (wakeLock == null) {
            wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GroupMessenger:send")
                .apply { acquire(2 * 60 * 60 * 1000L) }
        }
        if (intent?.action != ACTION_STOP) worker.looper.let { Handler(it).post { runJob() } }
        return START_STICKY
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        worker.quitSafely()
        super.onDestroy()
    }

    private fun counts(job: JSONObject?): Pair<Int, Int> {
        val items = job?.optJSONArray("items") ?: return 0 to 0
        var done = 0
        for (i in 0 until items.length()) {
            val s = items.getJSONObject(i).optString("status")
            if (s == "sent" || s == "failed") done++
        }
        return done to items.length()
    }

    private fun notification(done: Int, total: Int, finished: Boolean = false, failed: Int = 0) =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(
                if (finished) (if (failed > 0) "Sent ${done - failed} of $total · $failed didn't send" else "All $total messages sent ✅")
                else "Sending messages… $done of $total"
            )
            .setContentText(if (finished) "Tap to open Group Messenger" else "Keeps going with the screen off")
            .setProgress(if (finished) 0 else total, done, false)
            .setOngoing(!finished)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
            .apply {
                if (!finished) addAction(
                    0, "Stop",
                    PendingIntent.getService(
                        this@SendService, 1, Intent(this@SendService, SendService::class.java).setAction(ACTION_STOP),
                        PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }
            .build()

    private fun notifyProgress(job: JSONObject) {
        val (done, total) = counts(job)
        getSystemService(NotificationManager::class.java).notify(NOTE_ID, notification(done, total))
        main.post { listener?.invoke() }
    }

    /** Runs on the worker thread: sends every waiting message, one at a time. */
    @Synchronized private fun runJob() {
        var job = readJob(this) ?: return finish(null)
        val items = job.getJSONArray("items")
        // A message that was mid-send when Android closed us may already have gone out:
        // don't send it twice, flag it instead.
        for (i in 0 until items.length()) {
            val it = items.getJSONObject(i)
            if (it.optString("status") == "sending") {
                it.put("status", "failed").put("error", "Interrupted. Check Messages before resending")
            }
        }
        job.put("running", true)
        writeJob(this, job)
        notifyProgress(job)

        val imageUrl = job.optString("image", "")
        val jpeg = if (imageUrl.isNotEmpty()) Base64.decode(imageUrl.substringAfter(","), Base64.DEFAULT) else null
        var failsInARow = 0

        for (i in 0 until items.length()) {
            if (stopRequested) break
            val item = items.getJSONObject(i)
            if (item.optString("status") != "waiting") continue
            item.put("status", "sending")
            writeJob(this, job)
            notifyProgress(job)

            val error = try {
                if (jpeg != null) sendMms(item.getString("number"), item.getString("text"), jpeg)
                else sendSms(item.getString("number"), item.getString("text"))
            } catch (e: Exception) {
                e.message ?: "Could not send"
            }
            item.put("status", if (error == null) "sent" else "failed").put("error", error ?: "")
            failsInARow = if (error == null) 0 else failsInARow + 1
            if (failsInARow >= 3) {
                job.put("stoppedReason", "Stopped after 3 failures in a row: $error")
                stopRequested = true
            }
            writeJob(this, job)
            notifyProgress(job)
            if (!stopRequested) Thread.sleep(if (jpeg != null) 2500 else 1200) // gentle pace for the carrier
        }
        job.put("running", false)
        writeJob(this, job)
        finish(job)
    }

    private fun finish(job: JSONObject?) {
        main.post {
            if (job != null) {
                val items = job.getJSONArray("items")
                var failed = 0
                for (i in 0 until items.length()) if (items.getJSONObject(i).optString("status") == "failed") failed++
                val (done, total) = counts(job)
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
                if (total > 0 && !stopRequested) {
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTE_ID, notification(done, total, finished = true, failed = failed))
                } else {
                    getSystemService(NotificationManager::class.java).cancel(NOTE_ID)
                }
            } else ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            listener?.invoke()
            stopSelf()
        }
    }

    /** Waits for the carrier's answer. Returns null when sent, or a reason it wasn't. */
    private fun awaitSent(send: (PendingIntent) -> Unit, describe: (Int) -> String, timeoutSec: Long): String? {
        val action = "$packageName.SENT.${System.nanoTime()}"
        val latch = CountDownLatch(1)
        var result: String? = "No answer from the phone network"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                result = if (resultCode == Activity.RESULT_OK) null else describe(resultCode)
                latch.countDown()
            }
        }
        ContextCompat.registerReceiver(this, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            val pi = PendingIntent.getBroadcast(
                this, action.hashCode(), Intent(action).setPackage(packageName),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
            )
            send(pi)
            latch.await(timeoutSec, TimeUnit.SECONDS)
        } finally {
            try { unregisterReceiver(receiver) } catch (_: Exception) { }
        }
        return result
    }

    private fun sendSms(number: String, text: String): String? {
        val sms = smsManager(this)
        val parts = sms.divideMessage(text)
        return awaitSent({ pi ->
            val sent = ArrayList<PendingIntent?>(parts.size)
            for (i in parts.indices) sent.add(if (i == parts.size - 1) pi else null)
            sms.sendMultipartTextMessage(number, null, parts, sent, null)
        }, { "Carrier error $it" }, 60)
    }

    private fun sendMms(number: String, text: String, jpeg: ByteArray): String? {
        val dir = File(cacheDir, "mms").apply { mkdirs() }
        val file = File(dir, "send_${System.nanoTime()}.pdu")
        file.writeBytes(buildMms(number, text, jpeg))
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        for (pkg in listOf("com.android.phone", "com.android.mms.service")) {
            try { grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }
        }
        return try {
            awaitSent({ pi -> smsManager(this).sendMultimediaMessage(this, uri, null, null, pi) }, ::mmsError, 120)
        } finally {
            file.delete()
        }
    }
}

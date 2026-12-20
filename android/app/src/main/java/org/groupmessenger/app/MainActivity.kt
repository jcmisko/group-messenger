package org.groupmessenger.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Hosts the Group Messenger page (assets/www/index.html) and gives it what a web page can't have:
 * the phone's contacts, sending texts directly, sharing images to a chosen person, and receiving
 * text/images shared from other apps.
 */
class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var permissionCallbackId: String? = null
    @Volatile private var incoming: String? = null

    private val fileChooser =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data))
            fileCallback = null
        }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val id = permissionCallbackId
            permissionCallbackId = null
            if (id != null) callJs(id, JSONObject().put("granted", result.values.all { it }))
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#5b3fa8")

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web = WebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = false
        web.addJavascriptInterface(Bridge(), "Android")

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.host == "appassets.androidplatform.net") return false
                // sms:, mailto: and web links open in the right app
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, url))
                } catch (e: Exception) {
                    toastJs("No app found to open this.")
                }
                return true
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    fileChooser.launch(params.createIntent())
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    false
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })

        handleShare(intent)
        if (savedInstanceState != null) web.restoreState(savedInstanceState)
        else web.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (handleShare(intent)) web.evaluateJavascript("window.onNativeShare && window.onNativeShare()", null)
    }

    /** Text or an image shared to us from another app. Kept until the page picks it up. */
    private fun handleShare(intent: Intent?): Boolean {
        if (intent == null || intent.action != Intent.ACTION_SEND) return false
        val out = JSONObject()
        intent.getStringExtra(Intent.EXTRA_TEXT)?.let { out.put("text", it) }
        intent.getStringExtra(Intent.EXTRA_SUBJECT)?.let { out.put("subject", it) }
        val stream: Uri? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        if (stream != null && (intent.type ?: "").startsWith("image/")) {
            try {
                contentResolver.openInputStream(stream)?.use {
                    val bytes = it.readBytes()
                    out.put("image", "data:${intent.type};base64," + Base64.encodeToString(bytes, Base64.NO_WRAP))
                }
            } catch (_: Exception) { }
        }
        if (out.length() == 0) return false
        incoming = out.toString()
        intent.action = null
        return true
    }

    private fun callJs(id: String, data: JSONObject) {
        runOnUiThread {
            web.evaluateJavascript("window.__nativeCb && window.__nativeCb(${JSONObject.quote(id)}, $data)", null)
        }
    }

    private fun toastJs(msg: String) {
        runOnUiThread { web.evaluateJavascript("window.toast && toast(${JSONObject.quote(msg)})", null) }
    }

    private fun permissionsFor(name: String) = when (name) {
        "contacts" -> arrayOf(Manifest.permission.READ_CONTACTS)
        "sms" -> arrayOf(Manifest.permission.SEND_SMS)
        else -> emptyArray()
    }

    private fun writeShared(name: String, bytes: ByteArray): Uri {
        val dir = File(cacheDir, "shared").apply { mkdirs() }
        val f = File(dir, name)
        f.writeBytes(bytes)
        return FileProvider.getUriForFile(this, "$packageName.files", f)
    }

    private fun smsManager(): SmsManager =
        if (Build.VERSION.SDK_INT >= 31) getSystemService(SmsManager::class.java)
        else @Suppress("DEPRECATION") SmsManager.getDefault()

    /** Registers a one-time "sent" receiver and returns the PendingIntent that triggers it. */
    private fun sentIntent(id: String, describe: (Int) -> String, cleanup: () -> Unit = {}): PendingIntent {
        val action = "$packageName.SENT.$id"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                try { unregisterReceiver(this) } catch (_: Exception) { }
                cleanup()
                val ok = resultCode == Activity.RESULT_OK
                callJs(id, JSONObject().put("ok", ok).put("error", if (ok) "" else describe(resultCode)))
            }
        }
        ContextCompat.registerReceiver(this, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        return PendingIntent.getBroadcast(
            this, id.hashCode(), Intent(action).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
        )
    }

    private fun mmsError(code: Int) = when (code) {
        SmsManager.MMS_ERROR_NO_DATA_NETWORK -> "Picture texts need mobile data turned on"
        SmsManager.MMS_ERROR_UNABLE_CONNECT_MMS, SmsManager.MMS_ERROR_INVALID_APN -> "Couldn't reach the carrier's picture-message service"
        SmsManager.MMS_ERROR_HTTP_FAILURE -> "Carrier rejected the picture (it may be too big)"
        SmsManager.MMS_ERROR_RETRY -> "Carrier busy, try again"
        else -> "Picture text failed (code $code)"
    }

    /**
     * Builds a picture message (MMS "send request") in the standard OMA format:
     * the flyer image followed by the text, addressed to one person.
     */
    private fun buildMms(to: String, text: String, jpeg: ByteArray): ByteArray {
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
                write(0x8E); write(cstr(location))          // Content-Location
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
        out.write(part(byteArrayOf(0x03, 0x83.toByte(), 0x81.toByte(), 0xEA.toByte()), // text/plain; charset=utf-8
            "text.txt", "text", text.toByteArray(Charsets.UTF_8)))
        return out.toByteArray()
    }

    inner class Bridge {
        @JavascriptInterface fun isNative() = true

        @JavascriptInterface fun hasPermission(name: String): Boolean =
            permissionsFor(name).all {
                ContextCompat.checkSelfPermission(this@MainActivity, it) == PackageManager.PERMISSION_GRANTED
            }

        @JavascriptInterface fun requestPermission(id: String, name: String) {
            runOnUiThread {
                permissionCallbackId = id
                permissionLauncher.launch(permissionsFor(name))
            }
        }

        /** Every contact with a phone number or email: [{key, name, phone, email, note}] */
        @JavascriptInterface fun getContacts(): String {
            data class C(var name: String = "", var phone: String = "", var mobile: String = "",
                         var email: String = "", var note: String = "", var org: String = "")
            val byKey = LinkedHashMap<String, C>()
            val phoneType = ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE
            val emailType = ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE
            val noteType = ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE
            val orgType = ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE
            val cols = arrayOf(
                ContactsContract.Data.LOOKUP_KEY, ContactsContract.Data.DISPLAY_NAME_PRIMARY,
                ContactsContract.Data.MIMETYPE, ContactsContract.Data.DATA1, ContactsContract.Data.DATA2
            )
            try {
                contentResolver.query(
                    ContactsContract.Data.CONTENT_URI, cols,
                    "${ContactsContract.Data.MIMETYPE} IN (?,?,?,?)",
                    arrayOf(phoneType, emailType, noteType, orgType),
                    "${ContactsContract.Data.DISPLAY_NAME_PRIMARY} COLLATE LOCALIZED ASC"
                )?.use { cur ->
                    while (cur.moveToNext()) {
                        val key = cur.getString(0) ?: continue
                        val c = byKey.getOrPut(key) { C() }
                        if (c.name.isEmpty()) c.name = cur.getString(1) ?: ""
                        val value = (cur.getString(3) ?: "").trim()
                        if (value.isEmpty()) continue
                        when (cur.getString(2)) {
                            phoneType -> {
                                if (c.phone.isEmpty()) c.phone = value
                                if (c.mobile.isEmpty() &&
                                    cur.getInt(4) == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE) c.mobile = value
                            }
                            emailType -> if (c.email.isEmpty()) c.email = value
                            noteType -> if (c.note.isEmpty()) c.note = value.replace('\n', ' ')
                            orgType -> if (c.org.isEmpty()) c.org = value
                        }
                    }
                }
            } catch (e: SecurityException) {
                return "[]"
            }
            val arr = JSONArray()
            for ((key, c) in byKey) {
                val phone = c.mobile.ifEmpty { c.phone }
                if (phone.isEmpty() && c.email.isEmpty()) continue
                arr.put(JSONObject()
                    .put("key", key)
                    .put("name", c.name.ifEmpty { phone.ifEmpty { c.email } })
                    .put("phone", phone)
                    .put("email", c.email)
                    .put("note", listOf(c.org, c.note).filter { it.isNotEmpty() }.joinToString(" · ")))
            }
            return arr.toString()
        }

        /** Sends one private text from the phone's own number. Calls back {ok, error}. */
        @JavascriptInterface fun sendSms(id: String, number: String, text: String) {
            try {
                val sms = smsManager()
                val sent = sentIntent(id, { "Carrier error $it" })
                val parts = sms.divideMessage(text)
                val sentList = ArrayList<PendingIntent?>(parts.size)
                for (i in parts.indices) sentList.add(if (i == parts.size - 1) sent else null)
                sms.sendMultipartTextMessage(number, null, parts, sentList, null)
            } catch (e: Exception) {
                callJs(id, JSONObject().put("ok", false).put("error", e.message ?: "Could not send"))
            }
        }

        /** Sends one private picture text (flyer + message). Calls back {ok, error}. */
        @JavascriptInterface fun sendMms(id: String, number: String, text: String, imageDataUrl: String) {
            try {
                val jpeg = Base64.decode(imageDataUrl.substringAfter(","), Base64.DEFAULT)
                val dir = File(cacheDir, "mms").apply { mkdirs() }
                val file = File(dir, "send_${id.hashCode()}.pdu")
                file.writeBytes(buildMms(number, text, jpeg))
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", file)
                for (pkg in listOf("com.android.phone", "com.android.mms.service")) {
                    try { grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }
                }
                val sent = sentIntent(id, { mmsError(it) }) { file.delete() }
                smsManager().sendMultimediaMessage(this@MainActivity, uri, null, null, sent)
            } catch (e: Exception) {
                callJs(id, JSONObject().put("ok", false).put("error", e.message ?: "Could not send picture text"))
            }
        }

        /** Opens the Messages (or email) app with one person, the text and the flyer image filled in. */
        @JavascriptInterface fun shareTo(channel: String, to: String, subject: String, text: String, imageDataUrl: String) {
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_SEND).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    if (imageDataUrl.isNotEmpty()) {
                        val bytes = Base64.decode(imageDataUrl.substringAfter(","), Base64.DEFAULT)
                        val uri = writeShared("flyer.jpg", bytes)
                        intent.type = "image/jpeg"
                        intent.putExtra(Intent.EXTRA_STREAM, uri)
                        intent.clipData = ClipData.newRawUri("flyer", uri)
                    } else intent.type = "text/plain"
                    intent.putExtra(Intent.EXTRA_TEXT, text)
                    intent.putExtra("sms_body", text)
                    if (channel == "sms") {
                        intent.putExtra("address", to)
                        Telephony.Sms.getDefaultSmsPackage(this@MainActivity)?.let { intent.setPackage(it) }
                    } else {
                        intent.putExtra(Intent.EXTRA_EMAIL, arrayOf(to))
                        intent.putExtra(Intent.EXTRA_SUBJECT, subject)
                    }
                    try {
                        startActivity(intent)
                    } catch (e: Exception) {
                        intent.setPackage(null)
                        startActivity(Intent.createChooser(intent, "Send to $to"))
                    }
                } catch (e: Exception) {
                    toastJs("Couldn't open the messaging app: ${e.message}")
                }
            }
        }

        /** Saves a file by handing it to the share sheet (Drive, Files, email...). */
        @JavascriptInterface fun saveFile(name: String, mime: String, content: String) {
            runOnUiThread {
                try {
                    val uri = writeShared(name, content.toByteArray())
                    val intent = Intent(Intent.ACTION_SEND).setType(mime)
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    startActivity(Intent.createChooser(intent, "Save backup"))
                } catch (e: Exception) {
                    toastJs("Couldn't save: ${e.message}")
                }
            }
        }

        @JavascriptInterface fun copy(text: String) {
            runOnUiThread {
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("Group Messenger", text))
            }
        }

        /** Text/image shared from another app, if any (returned once). */
        @JavascriptInterface fun takeIncoming(): String {
            val v = incoming ?: return ""
            incoming = null
            return v
        }
    }
}

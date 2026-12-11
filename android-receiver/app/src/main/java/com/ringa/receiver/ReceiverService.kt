package com.ringa.receiver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.ActivityOptions
import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.HashMap

class ReceiverService : Service() {
    private val listenPort = 9090
    private val nsdServiceType = "_ringa-receiver._tcp."
    private val nsdServiceName = "RingaReceiver"
    private var server: AndroidMessageServer? = null
    private var nsdManager: NsdManager? = null
    private var nsdRegistrationListener: NsdManager.RegistrationListener? = null
    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val unlockRetryHandler = Handler(Looper.getMainLooper())
    private var unlockRetryAttempts = 0
    private val unlockRetryRunnable = object : Runnable {
        override fun run() {
            val applied = applyPendingClipboardIfUnlocked("unlock retry")
            if (applied || !PendingClipboardQueue.hasPending(applicationContext)) {
                unlockRetryAttempts = 0
                return
            }

            unlockRetryAttempts++
            if (unlockRetryAttempts >= UNLOCK_RETRY_LIMIT) {
                ReceiverState.log("[${nowString()}] Pending clipboard remains queued after unlock retries")
                unlockRetryAttempts = 0
                return
            }
            unlockRetryHandler.postDelayed(this, UNLOCK_RETRY_DELAY_MS)
        }
    }
    private val userPresentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_USER_PRESENT || action == Intent.ACTION_SCREEN_ON) {
                val event = if (action == Intent.ACTION_USER_PRESENT) "phone unlocked" else "screen on"
                ReceiverState.log("[${nowString()}] Android reported $event; checking pending clipboard")
                unlockRetryHandler.removeCallbacks(unlockRetryRunnable)
                unlockRetryAttempts = 0
                unlockRetryHandler.post(unlockRetryRunnable)
            }
        }
    }
    private var userPresentReceiverRegistered = false

    override fun onCreate() {
        super.onCreate()
        nsdManager = getSystemService(NSD_SERVICE) as NsdManager
        ensureNotificationChannel()
        registerUserPresentReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }

            else -> startReceiverIfNeeded()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        unlockRetryHandler.removeCallbacks(unlockRetryRunnable)
        unregisterUserPresentReceiver()
        stopReceiver()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        scheduleRestart()
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    private fun startReceiverIfNeeded() {
        try {
            val statusNotification = buildStatusNotification("Starting listener...")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    statusNotification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(NOTIFICATION_ID, statusNotification)
            }
        } catch (e: Exception) {
            ReceiverState.running = false
            ReceiverState.endpoint = "not running"
            ReceiverState.log("[${nowString()}] Foreground start blocked: ${e.message}")
            stopSelf()
            return
        }

        applyPendingClipboardIfUnlocked("service start")

        if (server != null) {
            updateStatusNotification("Listener already running")
            return
        }

        val localIp = getLocalIpv4Address()
        val endpoint = "http://$localIp:$listenPort/message"
        ReceiverState.endpoint = endpoint
        acquireLocks()

        val newServer = AndroidMessageServer(applicationContext, listenPort) { incomingRequest ->
            ReceiverState.log(incomingRequest.logLine)
            when {
                incomingRequest.requestType == "clipboard" -> {
                    handleClipboardRequest(incomingRequest.clipboardText)
                }

                !incomingRequest.dialNumber.isNullOrBlank() -> {
                    handleDialRequest(incomingRequest.dialNumber)
                }
            }
        }

        try {
            newServer.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            server = newServer
            registerNsdService(listenPort)
            ReceiverState.running = true
            ReceiverState.log("[${nowString()}] Server started on $endpoint")
            updateStatusNotification("Listening on $endpoint")
        } catch (e: Exception) {
            ReceiverState.running = false
            ReceiverState.log("[${nowString()}] Start failed: ${e.message}")
            updateStatusNotification("Failed: ${e.message}")
        }
    }

    private fun stopReceiver() {
        unregisterNsdService()
        server?.stop()
        server = null
        releaseLocks()
        ReceiverState.running = false
        ReceiverState.endpoint = "not running"
        ReceiverState.log("[${nowString()}] Server stopped")
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun scheduleRestart() {
        val restartIntent = Intent(this, BootReceiver::class.java).apply {
            action = ACTION_RESTART
        }
        val restartPendingIntent = PendingIntent.getBroadcast(
            this,
            200,
            restartIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val alarmManager = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val triggerAt = SystemClock.elapsedRealtime() + 1500L
        alarmManager.setExactAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            triggerAt,
            restartPendingIntent,
        )
    }

    private fun acquireLocks() {
        if (cpuWakeLock == null) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
            cpuWakeLock = powerManager?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "RingaReceiver::CpuWakeLock",
            )?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }

        if (wifiLock == null) {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiLock = wifiManager?.createWifiLock(
                WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                "RingaReceiver::WifiLock",
            )?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        cpuWakeLock?.let { lock ->
            if (lock.isHeld) {
                lock.release()
            }
        }
        cpuWakeLock = null

        wifiLock?.let { lock ->
            if (lock.isHeld) {
                lock.release()
            }
        }
        wifiLock = null
    }

    private fun handleDialRequest(rawNumber: String) {
        val number = rawNumber.trim()
        if (number.isEmpty()) {
            return
        }

        if (!ReceiverState.appInForeground) {
            if (ReceiverPrefs.shouldUseRootDirectDial(this)) {
                if (launchDialerViaRoot(number)) {
                    ReceiverState.log("[${nowString()}] Opened dialer with root: $number")
                    return
                }
                ReceiverState.log(
                    "[${nowString()}] Root dial launch failed; fallback to notification: $number",
                )
            } else {
                ReceiverState.log("[${nowString()}] Dial request queued via notification: $number")
            }
            postDialNotification(number)
            return
        }

        try {
            launchDialerViaPendingIntent(number)
            ReceiverState.log("[${nowString()}] Opened dialer with: $number")
        } catch (e: Exception) {
            ReceiverState.log("[${nowString()}] Dialer launch failed: ${e.message}")
            postDialNotification(number)
        }
    }

    private fun handleClipboardRequest(rawText: String?) {
        if (rawText == null) {
            ReceiverState.log("[${nowString()}] Clipboard request missing text payload")
            return
        }

        try {
            val result = PendingClipboardQueue.receiveText(this, rawText)
            if (result.queuedUntilUnlock) {
                ReceiverState.log("[${nowString()}] Clipboard queued until phone is unlocked (${result.size} chars)")
            } else {
                ReceiverState.log("[${nowString()}] Clipboard updated (${result.size} chars)")
            }
        } catch (e: Exception) {
            ReceiverState.log("[${nowString()}] Clipboard update failed: ${e.message}")
        }
    }

    private fun applyPendingClipboardIfUnlocked(reason: String): Boolean {
        try {
            val result = PendingClipboardQueue.applyPendingIfUnlocked(this) ?: return false
            val payload = if (result.isImage) "${result.size} bytes" else "${result.size} chars"
            ReceiverState.log("[${nowString()}] Pending clipboard applied ($payload; $reason)")
            return true
        } catch (e: Exception) {
            ReceiverState.log("[${nowString()}] Pending clipboard update failed: ${e.message}")
            return false
        }
    }

    private fun registerUserPresentReceiver() {
        if (userPresentReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(userPresentReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(userPresentReceiver, filter)
            }
            userPresentReceiverRegistered = true
        } catch (e: Exception) {
            ReceiverState.log("[${nowString()}] Unlock listener registration failed: ${e.message}")
        }
    }

    private fun unregisterUserPresentReceiver() {
        if (!userPresentReceiverRegistered) return
        try {
            unregisterReceiver(userPresentReceiver)
        } catch (e: Exception) {
            ReceiverState.log("[${nowString()}] Unlock listener removal failed: ${e.message}")
        }
        userPresentReceiverRegistered = false
    }

    private fun launchDialerViaPendingIntent(number: String) {
        val dialIntent = Intent(Intent.ACTION_DIAL).apply {
            data = Uri.parse("tel:${Uri.encode(number)}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pendingDial = PendingIntent.getActivity(
            this,
            101,
            dialIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val options = ActivityOptions.makeBasic().apply {
                pendingIntentBackgroundActivityStartMode =
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
            }
            pendingDial.send(
                this,
                0,
                null,
                null,
                null,
                null,
                options.toBundle(),
            )
            return
        }

        pendingDial.send()
    }

    private fun launchDialerViaRoot(number: String): Boolean {
        val command = "am start -a android.intent.action.DIAL -d tel:${Uri.encode(number)}"
        return try {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText().trim() }
            val exitCode = process.waitFor()
            if (exitCode == 0) {
                true
            } else {
                val suffix = if (output.isNotEmpty()) ": $output" else ""
                ReceiverState.log("[${nowString()}] Root command exit=$exitCode$suffix")
                false
            }
        } catch (e: Exception) {
            ReceiverState.log("[${nowString()}] Root command failed: ${e.message}")
            false
        }
    }

    private fun registerNsdService(port: Int) {
        val manager = nsdManager ?: return
        unregisterNsdService()

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = nsdServiceName
            serviceType = nsdServiceType
            setPort(port)
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                ReceiverState.log("[${nowString()}] mDNS registered: ${info.serviceName} ${info.serviceType}")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                ReceiverState.log("[${nowString()}] mDNS registration failed: code=$errorCode")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                ReceiverState.log("[${nowString()}] mDNS unregistered: ${info.serviceName}")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                ReceiverState.log("[${nowString()}] mDNS unregistration failed: code=$errorCode")
            }
        }

        nsdRegistrationListener = listener
        try {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            ReceiverState.log("[${nowString()}] mDNS register error: ${e.message}")
        }
    }

    private fun unregisterNsdService() {
        val manager = nsdManager ?: return
        val listener = nsdRegistrationListener ?: return
        try {
            manager.unregisterService(listener)
        } catch (_: Exception) {
            // Ignore stale listener/unregister errors during shutdown.
        } finally {
            nsdRegistrationListener = null
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Ringa Receiver",
            NotificationManager.IMPORTANCE_LOW,
        )
        channel.lockscreenVisibility = Notification.VISIBILITY_SECRET
        nm.createNotificationChannel(channel)
        val dialChannel = NotificationChannel(
            DIAL_CHANNEL_ID,
            "Ringa Dial Requests",
            NotificationManager.IMPORTANCE_HIGH,
        )
        dialChannel.description = "Tap to open the dialer for incoming browser dial requests."
        nm.createNotificationChannel(dialChannel)
    }

    private fun buildStatusNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPendingIntent = PendingIntent.getActivity(
            this,
            1,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Ringa Receiver")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setContentIntent(openPendingIntent)
            .build()
    }

    private fun updateStatusNotification(contentText: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildStatusNotification(contentText))
    }

    private fun postDialNotification(number: String) {
        val dialIntent = Intent(Intent.ACTION_DIAL).apply {
            data = Uri.parse("tel:${Uri.encode(number)}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pendingDial = PendingIntent.getActivity(
            this,
            100,
            dialIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, DIAL_CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }

        val notification = builder
            .setContentTitle("Dial request")
            .setContentText("Tap to dial $number")
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setAutoCancel(true)
            .setContentIntent(pendingDial)
            .setCategory(Notification.CATEGORY_CALL)
            .setPriority(Notification.PRIORITY_HIGH)
            .build()

        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(DIAL_NOTIFICATION_ID, notification)
    }

    private fun getLocalIpv4Address(): String {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "0.0.0.0"
        for (networkInterface in Collections.list(interfaces)) {
            if (!networkInterface.isUp || networkInterface.isLoopback) {
                continue
            }
            val addresses = networkInterface.inetAddresses
            for (address in Collections.list(addresses)) {
                if (address is Inet4Address && !address.isLoopbackAddress) {
                    return address.hostAddress ?: "0.0.0.0"
                }
            }
        }
        return "0.0.0.0"
    }

    companion object {
        private const val CHANNEL_ID = "ringa_receiver"
        private const val DIAL_CHANNEL_ID = "ringa_dial"
        private const val NOTIFICATION_ID = 1001
        private const val DIAL_NOTIFICATION_ID = 1002
        private const val ACTION_START = "com.ringa.receiver.action.START"
        private const val ACTION_STOP = "com.ringa.receiver.action.STOP"
        const val ACTION_RESTART = "com.ringa.receiver.action.RESTART"
        private const val UNLOCK_RETRY_DELAY_MS = 250L
        private const val UNLOCK_RETRY_LIMIT = 20

        fun start(context: Context) {
            val intent = Intent(context, ReceiverService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, ReceiverService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}

data class IncomingRequest(
    val requestType: String,
    val logLine: String,
    val dialNumber: String?,
    val clipboardText: String?,
)

data class ClipboardFetchResult(
    val status: NanoHTTPD.Response.Status,
    val body: String,
    val logMessage: String,
)

data class RootClipboardReadResult(
    val ok: Boolean,
    val clipboardText: String? = null,
    val errorMessage: String? = null,
)

class AndroidMessageServer(
    private val context: Context,
    port: Int,
    private val onMessageLine: (IncomingRequest) -> Unit,
) : NanoHTTPD("0.0.0.0", port) {

    override fun serve(session: IHTTPSession): Response {
        if (session.method == Method.OPTIONS) {
            return jsonResponse(Response.Status.NO_CONTENT, """{"ok":true}""")
        }

        if (session.uri != "/message") {
            return jsonResponse(Response.Status.NOT_FOUND, """{"ok":false,"error":"not found"}""")
        }

        if (session.method != Method.POST) {
            return jsonResponse(
                Response.Status.METHOD_NOT_ALLOWED,
                """{"ok":false,"error":"method not allowed"}""",
            )
        }

        return try {
            val files = HashMap<String, String>()
            session.parseBody(files)
            val rawBody = files["postData"] ?: "{}"
            val json = JSONObject(rawBody)
            val source = json.optString("source", "terminal-host").ifBlank { "terminal-host" }
            val requestType = extractRequestType(json)
            val dialNumber = extractDialNumber(json)
            val clipboardText = extractClipboardText(json)
            if (requestType == "clipboard" && clipboardText == null) {
                throw IllegalArgumentException("clipboard request missing clipboard_text payload")
            }
            if (requestType == "clipboard_image") {
                val mimeType = json.optString("image_mime_type", "")
                val imageData = json.optString("image_data_b64", "")
                if (imageData.isEmpty()) {
                    throw IllegalArgumentException("clipboard image request missing image_data_b64")
                }
                val result = PendingClipboardQueue.receiveImage(context, mimeType, imageData)
                val delivery = if (result.queuedUntilUnlock) {
                    "queued until phone is unlocked"
                } else {
                    "updated"
                }
                onMessageLine(
                    IncomingRequest(
                        requestType = requestType,
                        logLine = "[${nowString()}] $source: image clipboard $delivery (${result.size} bytes, $mimeType)",
                        dialNumber = null,
                        clipboardText = null,
                    ),
                )
                return jsonResponse(Response.Status.OK, """{"ok":true}""")
            }
            if (requestType == "clipboard_fetch") {
                val fetchResult = buildClipboardFetchResult()
                onMessageLine(
                    IncomingRequest(
                        requestType = requestType,
                        logLine = "[${nowString()}] $source: ${fetchResult.logMessage}",
                        dialNumber = null,
                        clipboardText = null,
                    ),
                )
                return jsonResponse(fetchResult.status, fetchResult.body)
            }
            val message = extractDisplayMessage(
                json = json,
                fallbackRaw = rawBody,
                requestType = requestType,
                dialNumber = dialNumber,
                clipboardText = clipboardText,
            )

            onMessageLine(
                IncomingRequest(
                    requestType = requestType,
                    logLine = "[${nowString()}] $source: $message",
                    dialNumber = dialNumber,
                    clipboardText = clipboardText,
                ),
            )
            jsonResponse(Response.Status.OK, """{"ok":true}""")
        } catch (e: Exception) {
            jsonResponse(
                Response.Status.BAD_REQUEST,
                """{"ok":false,"error":"${escapeForJson(e.message ?: "invalid request")}"}""",
            )
        }
    }

    private fun jsonResponse(status: Response.Status, body: String): Response {
        return newFixedLengthResponse(status, "application/json; charset=utf-8", body).apply {
            addHeader("Access-Control-Allow-Origin", "*")
            addHeader("Access-Control-Allow-Headers", "Content-Type")
            addHeader("Access-Control-Allow-Methods", "POST, OPTIONS")
        }
    }

    private fun extractRequestType(json: JSONObject): String {
        val topLevelType = json.optString("request_type", "").trim()
        if (topLevelType.isNotEmpty()) {
            return topLevelType
        }

        val browserPayload = json.optJSONObject("browser_payload") ?: return ""
        return browserPayload.optString("request_type", "").trim()
    }

    private fun extractDialNumber(json: JSONObject): String? {
        val topLevelNumber = json.optString("dial_number", "").trim()
        if (topLevelNumber.isNotEmpty()) {
            return topLevelNumber
        }

        val browserPayload = json.optJSONObject("browser_payload") ?: return null
        val nestedNumber = browserPayload.optString("dial_number", "").trim()
        if (nestedNumber.isNotEmpty()) {
            return nestedNumber
        }
        return null
    }

    private fun extractClipboardText(json: JSONObject): String? {
        extractClipboardTextFromObject(json)?.let { return it }
        val browserPayload = json.optJSONObject("browser_payload") ?: return null
        return extractClipboardTextFromObject(browserPayload)
    }

    private fun extractClipboardTextFromObject(json: JSONObject): String? {
        if (json.has("clipboard_text") && !json.isNull("clipboard_text")) {
            return json.optString("clipboard_text", "")
        }

        if (json.has("clipboard_text_b64") && !json.isNull("clipboard_text_b64")) {
            return decodeClipboardBase64(json.getString("clipboard_text_b64"))
        }

        return null
    }

    private fun decodeClipboardBase64(value: String): String {
        return try {
            String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("invalid clipboard_text_b64", e)
        }
    }

    private fun buildClipboardFetchResult(): ClipboardFetchResult {
        if (!ReceiverState.appInForeground && ReceiverPrefs.shouldUseRootClipboardExport(context)) {
            val rootResult = readClipboardViaRoot()
            if (rootResult.ok) {
                val clipboardText = rootResult.clipboardText.orEmpty()
                return encodeClipboardFetchResult(
                    clipboardText = clipboardText,
                    logMessage = "clipboard fetch via root -> ${clipboardText.length} chars",
                )
            }

            val errorMessage = rootResult.errorMessage ?: "root clipboard export failed"
            return ClipboardFetchResult(
                status = Response.Status.INTERNAL_ERROR,
                body = """{"ok":false,"error":"${escapeForJson(errorMessage)}"}""",
                logMessage = "clipboard fetch via root failed -> $errorMessage",
            )
        }

        if (!ReceiverState.appInForeground) {
            return ClipboardFetchResult(
                status = Response.Status.CONFLICT,
                body = """{"ok":false,"error":"clipboard export requires the Ringa app to stay open on the phone"}""",
                logMessage = "clipboard fetch denied -> app not in foreground",
            )
        }

        val clipboardManager = context.getSystemService(ClipboardManager::class.java)
        if (clipboardManager == null) {
            return ClipboardFetchResult(
                status = Response.Status.INTERNAL_ERROR,
                body = """{"ok":false,"error":"ClipboardManager unavailable"}""",
                logMessage = "clipboard fetch failed -> ClipboardManager unavailable",
            )
        }

        val clipboardText = clipboardManager.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(context)
            ?.toString()
            .orEmpty()
        return encodeClipboardFetchResult(
            clipboardText = clipboardText,
            logMessage = "clipboard fetch -> ${clipboardText.length} chars",
        )
    }

    private fun encodeClipboardFetchResult(clipboardText: String, logMessage: String): ClipboardFetchResult {
        val encoded = Base64.encodeToString(
            clipboardText.toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP,
        )
        return ClipboardFetchResult(
            status = Response.Status.OK,
            body = """{"ok":true,"clipboard_text_b64":"${escapeForJson(encoded)}","clipboard_length":${clipboardText.length}}""",
            logMessage = logMessage,
        )
    }

    private fun readClipboardViaRoot(): RootClipboardReadResult {
        val deviceId = ReceiverPrefs.getLastClipboardDeviceId(context)
        val escapedPackagePath = shellSingleQuote(context.packageCodePath)
        val command =
            "CLASSPATH=$escapedPackagePath app_process /system/bin com.ringa.receiver.RootClipboardBridge get-primary-clip-b64 $deviceId"

        return try {
            val process = ProcessBuilder("su", "2000", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText().trim() }
            val exitCode = process.waitFor()
            if (exitCode != 0) {
                val message = if (output.isNotEmpty()) output else "exit=$exitCode"
                return RootClipboardReadResult(ok = false, errorMessage = message)
            }

            if (!output.startsWith("OK:")) {
                val message = if (output.isNotEmpty()) output else "unexpected root helper output"
                return RootClipboardReadResult(ok = false, errorMessage = message)
            }

            val encoded = output.removePrefix("OK:")
            val clipboardText = try {
                String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
            } catch (e: IllegalArgumentException) {
                return RootClipboardReadResult(
                    ok = false,
                    errorMessage = "invalid base64 from root helper",
                )
            }

            RootClipboardReadResult(ok = true, clipboardText = clipboardText)
        } catch (e: Exception) {
            RootClipboardReadResult(ok = false, errorMessage = e.message ?: "root clipboard export failed")
        }
    }

    private fun shellSingleQuote(value: String): String {
        return "'" + value.replace("'", "'\"'\"'") + "'"
    }

    private fun extractDisplayMessage(
        json: JSONObject,
        fallbackRaw: String,
        requestType: String,
        dialNumber: String?,
        clipboardText: String?,
    ): String {
        if (!dialNumber.isNullOrBlank()) {
            return "dial request -> $dialNumber"
        }

        if (requestType == "clipboard" || clipboardText != null) {
            val length = clipboardText?.length ?: 0
            return "clipboard update -> $length chars"
        }

        val message = json.optString("message", "").trim()
        if (message.isNotEmpty()) {
            return message
        }

        val browserPayload = json.optJSONObject("browser_payload")
        val browserMessage = browserPayload?.optString("message", "")?.trim().orEmpty()
        if (browserMessage.isNotEmpty()) {
            return browserMessage
        }

        return fallbackRaw
    }
}

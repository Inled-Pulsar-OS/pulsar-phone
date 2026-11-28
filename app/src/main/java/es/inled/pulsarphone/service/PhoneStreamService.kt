package es.inled.pulsarphone.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.view.Display
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.google.gson.Gson
import es.inled.pulsarphone.PulsarPhoneApp
import es.inled.pulsarphone.R
import es.inled.pulsarphone.net.PulsarApiClient
import es.inled.pulsarphone.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Collections
import java.util.UUID

class PhoneStreamService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val gson = Gson()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var imageThread: HandlerThread? = null
    private var imageHandler: Handler? = null
    private var serverSocket: ServerSocket? = null
    private var isRunning = false

    private val clientStreams = Collections.synchronizedList(ArrayList<BufferedOutputStream>())
    private val audioClientStreams = Collections.synchronizedList(ArrayList<BufferedOutputStream>())
    private var audioRecord: AudioRecord? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    @Volatile private var latestJpegBytes: ByteArray? = null

    private var screenWidth = 720
    private var screenHeight = 1600
    private var screenDensity = 320

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopStreaming()
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)

        if (resultCode == 0 || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundServiceNotification()
        startCaptureAndServer(resultCode, data)

        return START_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.stream_service_title),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.stream_service_desc)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun startForegroundServiceNotification() {
        val stopIntent = Intent(this, PhoneStreamService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val appIntent = Intent(this, MainActivity::class.java)
        val appPending = PendingIntent.getActivity(
            this, 0, appIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_screen_share)
            .setContentTitle(getString(R.string.stream_service_title))
            .setContentText(getString(R.string.stream_service_desc))
            .setContentIntent(appPending)
            .addAction(R.drawable.ic_close, getString(R.string.btn_stop_cast), stopPending)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startCaptureAndServer(resultCode: Int, data: Intent) {
        try {
            isRunning = true
            activeInstance = this

            // Calculate screen size & scale to ~720p width for high speed streaming
            val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            windowManager.defaultDisplay.getRealMetrics(metrics)

            val realW = metrics.widthPixels
            val realH = metrics.heightPixels
            val targetW = 720
            val scale = targetW.toFloat() / realW.toFloat()
            val targetH = (realH * scale).toInt()
            val evenH = (targetH / 2) * 2

            screenWidth = realW
            screenHeight = realH
            screenDensity = metrics.densityDpi

            val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = projectionManager.getMediaProjection(resultCode, data)
            if (proj == null) {
                Log.e(TAG, "MediaProjection is null")
                stopStreaming()
                stopSelf()
                return
            }
            mediaProjection = proj

            // Dedicated background handler thread to process frames without dropping UI frames
            val thread = HandlerThread("PulsarImageThread").apply { start() }
            imageThread = thread
            val handler = Handler(thread.looper)
            imageHandler = handler

            // IMPORTANT: In Android 14+ (API 34), callback MUST be registered prior to createVirtualDisplay
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    super.onStop()
                    Log.i(TAG, "MediaProjection stopped by system")
                    stopStreaming()
                    stopSelf()
                }
            }, handler)

            imageReader = ImageReader.newInstance(targetW, evenH, PixelFormat.RGBA_8888, 2)
            virtualDisplay = proj.createVirtualDisplay(
                "PulsarPhoneDisplay",
                targetW,
                evenH,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                null,
                handler
            )

            imageReader?.setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    processFrame(image, targetW, evenH)
                } catch (e: Exception) {
                    // Ignore transient frame errors
                } finally {
                    image.close()
                }
            }, handler)

            startAudioCapture()
            setupDisplayListener()
            startHttpServer()
            registerWithPcBridge()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start screen capture: ${t.message}", t)
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(this, "Error al capturar pantalla: ${t.message}", Toast.LENGTH_LONG).show()
            }
            stopStreaming()
            stopSelf()
        }
    }

    private fun processFrame(image: Image, width: Int, height: Int) {
        val plane = image.planes.getOrNull(0) ?: return
        val buffer: ByteBuffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        val strideWidth = rowStride / pixelStride
        val requiredBytes = strideWidth * height * 4

        if (buffer.remaining() < requiredBytes) {
            return
        }

        val bitmap = Bitmap.createBitmap(
            strideWidth,
            height,
            Bitmap.Config.ARGB_8888
        )
        bitmap.copyPixelsFromBuffer(buffer)

        val finalBitmap = if (strideWidth == width) {
            bitmap
        } else {
            Bitmap.createBitmap(bitmap, 0, 0, width, height)
        }

        val bos = ByteArrayOutputStream()
        finalBitmap.compress(Bitmap.CompressFormat.JPEG, 75, bos)
        val jpegBytes = bos.toByteArray()
        latestJpegBytes = jpegBytes

        if (strideWidth != width) {
            bitmap.recycle()
        }
        finalBitmap.recycle()

        // Push frame to MJPEG subscribers
        synchronized(clientStreams) {
            val iterator = clientStreams.iterator()
            val header = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpegBytes.size}\r\n\r\n".toByteArray()
            val trailer = "\r\n".toByteArray()

            while (iterator.hasNext()) {
                val out = iterator.next()
                try {
                    out.write(header)
                    out.write(jpegBytes)
                    out.write(trailer)
                    out.flush()
                } catch (e: Exception) {
                    iterator.remove()
                }
            }
        }
    }

    private fun startAudioCapture() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaProjection != null) {
            try {
                val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val sampleRate = 44100
                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()

                val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                val bufferSize = minBuf.coerceAtLeast(8192)

                audioRecord = AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(config)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferSize)
                    .build()

                audioRecord?.startRecording()

                serviceScope.launch(Dispatchers.IO) {
                    val pcmBuffer = ByteArray(4096)
                    while (isRunning && audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        val read = audioRecord?.read(pcmBuffer, 0, pcmBuffer.size) ?: 0
                        if (read > 0) {
                            synchronized(audioClientStreams) {
                                val iter = audioClientStreams.iterator()
                                while (iter.hasNext()) {
                                    val clientOut = iter.next()
                                    try {
                                        clientOut.write(pcmBuffer, 0, read)
                                        clientOut.flush()
                                    } catch (e: Exception) {
                                        iter.remove()
                                    }
                                }
                            }
                        }
                    }
                }
                Log.i(TAG, "AudioPlaybackCapture recording started successfully")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start AudioPlaybackCapture: ${e.message}")
            }
        }
    }

    private fun setupDisplayListener() {
        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {}
                override fun onDisplayRemoved(displayId: Int) {}
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId == Display.DEFAULT_DISPLAY) {
                        onOrientationChanged()
                    }
                }
            }
            dm.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
            displayListener = listener
        } catch (e: Exception) {
            Log.w(TAG, "Could not register display listener: ${e.message}")
        }
    }

    private fun onOrientationChanged() {
        try {
            val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            windowManager.defaultDisplay.getRealMetrics(metrics)

            val realW = metrics.widthPixels
            val realH = metrics.heightPixels
            val isLandscape = realW > realH

            val targetW = if (isLandscape) 1280 else 720
            val scale = targetW.toFloat() / realW.toFloat()
            val targetH = (realH * scale).toInt()
            val evenH = (targetH / 2) * 2

            if (screenWidth != realW || screenHeight != realH) {
                screenWidth = realW
                screenHeight = realH
                screenDensity = metrics.densityDpi

                virtualDisplay?.resize(targetW, evenH, metrics.densityDpi)
                Log.i(TAG, "VirtualDisplay resized for rotation: $targetW x $evenH (isLandscape=$isLandscape)")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error handling rotation: ${e.message}")
        }
    }

    private fun createWavHeader(sampleRate: Int, channels: Int): ByteArray {
        val totalAudioLen = 0x7fffffff - 36
        val totalDataLen = totalAudioLen + 36
        val byteRate = 16 * sampleRate * channels / 8

        val header = ByteArray(44)
        header[0] = 'R'.code.toByte()
        header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte()
        header[3] = 'F'.code.toByte()
        header[4] = (totalDataLen and 0xff).toByte()
        header[5] = ((totalDataLen shr 8) and 0xff).toByte()
        header[6] = ((totalDataLen shr 16) and 0xff).toByte()
        header[7] = ((totalDataLen shr 24) and 0xff).toByte()
        header[8] = 'W'.code.toByte()
        header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte()
        header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte()
        header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte()
        header[15] = ' '.code.toByte()
        header[16] = 16
        header[17] = 0
        header[18] = 0
        header[19] = 0
        header[20] = 1 // PCM
        header[21] = 0
        header[22] = channels.toByte()
        header[23] = 0
        header[24] = (sampleRate and 0xff).toByte()
        header[25] = ((sampleRate shr 8) and 0xff).toByte()
        header[26] = ((sampleRate shr 16) and 0xff).toByte()
        header[27] = ((sampleRate shr 24) and 0xff).toByte()
        header[28] = (byteRate and 0xff).toByte()
        header[29] = ((byteRate shr 8) and 0xff).toByte()
        header[30] = ((byteRate shr 16) and 0xff).toByte()
        header[31] = ((byteRate shr 24) and 0xff).toByte()
        header[32] = (channels * 16 / 8).toByte()
        header[33] = 0
        header[34] = 16 // 16 bits per sample
        header[35] = 0
        header[36] = 'd'.code.toByte()
        header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte()
        header[39] = 'a'.code.toByte()
        header[40] = (totalAudioLen and 0xff).toByte()
        header[41] = ((totalAudioLen shr 8) and 0xff).toByte()
        header[42] = ((totalAudioLen shr 16) and 0xff).toByte()
        header[43] = ((totalAudioLen shr 24) and 0xff).toByte()
        return header
    }

    private fun startHttpServer() {
        serviceScope.launch {
            try {
                serverSocket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress("0.0.0.0", STREAM_PORT))
                }
                Log.i(TAG, "PhoneStreamService HTTP server started on port $STREAM_PORT")

                while (isRunning) {
                    val client = serverSocket?.accept() ?: break
                    serviceScope.launch {
                        handleHttpClient(client)
                    }
                }
            } catch (e: Exception) {
                if (isRunning) {
                    Log.e(TAG, "Server socket error: ${e.message}")
                }
            }
        }
    }

    private fun handleHttpClient(socket: Socket) {
        try {
            socket.soTimeout = 0 // Keep connection open for MJPEG stream
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val out = BufferedOutputStream(socket.getOutputStream())

            val reqLine = reader.readLine() ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) return

            val method = parts[0]
            val path = parts[1].substringBefore("?")

            var contentLength = 0
            var tokenHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val lower = line.lowercase()
                if (lower.startsWith("content-length:")) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                } else if (lower.startsWith("x-pulsar-token:")) {
                    tokenHeader = line.substringAfter(":").trim()
                }
            }

            if (method.equals("OPTIONS", ignoreCase = true)) {
                val response = "HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Allow-Methods: GET, POST, OPTIONS\r\nAccess-Control-Allow-Headers: Content-Type, X-Pulsar-Token\r\n\r\n"
                out.write(response.toByteArray())
                out.flush()
                socket.close()
                return
            }

            // Security Token Verification
            val expectedToken = PulsarPhoneApp.instance.getConfig().token
            val queryToken = if (parts.size > 1 && parts[1].contains("token=")) {
                parts[1].substringAfter("token=").substringBefore("&")
            } else ""
            val clientToken = tokenHeader ?: if (queryToken.isNotBlank()) queryToken else null

            val clientIp = socket.inetAddress?.hostAddress ?: ""
            val pcIp = PulsarPhoneApp.instance.getConfig().pcIp
            val isFromPairedPc = pcIp.isNotBlank() && (clientIp == pcIp || clientIp == "127.0.0.1")

            if (expectedToken.isNotBlank() && clientToken != expectedToken && !isFromPairedPc) {
                val errResp = "HTTP/1.1 401 Unauthorized\r\nAccess-Control-Allow-Origin: *\r\nContent-Type: application/json\r\n\r\n{\"error\":\"Unauthorized: Invalid X-Pulsar-Token\"}"
                out.write(errResp.toByteArray())
                out.flush()
                socket.close()
                return
            }

            when {
                path == "/stream/audio.wav" -> {
                    val wavHeader = createWavHeader(sampleRate = 44100, channels = 2)
                    val header = "HTTP/1.1 200 OK\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Content-Type: audio/wav\r\n" +
                            "Cache-Control: no-cache\r\n" +
                            "Connection: close\r\n\r\n"
                    out.write(header.toByteArray())
                    out.write(wavHeader)
                    out.flush()

                    audioClientStreams.add(out)
                }
                path == "/stream/screen.mjpeg" -> {
                    val header = "HTTP/1.1 200 OK\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Connection: close\r\n" +
                            "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                            "Content-Type: multipart/x-mixed-replace; boundary=--frame\r\n\r\n"
                    out.write(header.toByteArray())
                    out.flush()

                    clientStreams.add(out)
                }
                path == "/stream/frame.jpg" -> {
                    val frame = latestJpegBytes
                    if (frame != null) {
                        val header = "HTTP/1.1 200 OK\r\n" +
                                "Access-Control-Allow-Origin: *\r\n" +
                                "Content-Type: image/jpeg\r\n" +
                                "Content-Length: ${frame.size}\r\n\r\n"
                        out.write(header.toByteArray())
                        out.write(frame)
                        out.flush()
                    } else {
                        val resp = "HTTP/1.1 404 Not Found\r\n\r\n"
                        out.write(resp.toByteArray())
                        out.flush()
                    }
                    socket.close()
                }
                path == "/stream/info" -> {
                    val info = mapOf(
                        "deviceId" to getUniqueDeviceId(this),
                        "deviceName" to "${Build.MANUFACTURER} ${Build.MODEL}",
                        "width" to screenWidth,
                        "height" to screenHeight,
                        "density" to screenDensity,
                        "accessibilityActive" to PulsarAccessibilityService.isConnected()
                    )
                    val json = gson.toJson(info)
                    val resp = "HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nContent-Type: application/json\r\nContent-Length: ${json.length}\r\n\r\n$json"
                    out.write(resp.toByteArray())
                    out.flush()
                    socket.close()
                }
                path == "/control/touch" && method.equals("POST", ignoreCase = true) -> {
                    val charArray = CharArray(contentLength)
                    reader.read(charArray, 0, contentLength)
                    val body = String(charArray)
                    val data = gson.fromJson(body, Map::class.java)

                    val action = data["action"] as? String ?: "click"
                    val xRatio = (data["x"] as? Number)?.toFloat() ?: 0.5f
                    val yRatio = (data["y"] as? Number)?.toFloat() ?: 0.5f

                    val pxX = (xRatio * screenWidth).coerceIn(0f, screenWidth.toFloat())
                    val pxY = (yRatio * screenHeight).coerceIn(0f, screenHeight.toFloat())

                    val success = if (action == "swipe") {
                        val startX = ((data["startX"] as? Number)?.toFloat() ?: xRatio) * screenWidth
                        val startY = ((data["startY"] as? Number)?.toFloat() ?: yRatio) * screenHeight
                        val endX = ((data["endX"] as? Number)?.toFloat() ?: xRatio) * screenWidth
                        val endY = ((data["endY"] as? Number)?.toFloat() ?: yRatio) * screenHeight
                        val dur = (data["duration"] as? Number)?.toLong() ?: 200L
                        PulsarAccessibilityService.swipe(startX, startY, endX, endY, dur)
                    } else {
                        PulsarAccessibilityService.click(pxX, pxY)
                    }

                    val respJson = gson.toJson(mapOf("success" to success))
                    val resp = "HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nContent-Type: application/json\r\nContent-Length: ${respJson.length}\r\n\r\n$respJson"
                    out.write(resp.toByteArray())
                    out.flush()
                    socket.close()
                }
                path == "/control/key" && method.equals("POST", ignoreCase = true) -> {
                    val charArray = CharArray(contentLength)
                    reader.read(charArray, 0, contentLength)
                    val body = String(charArray)
                    val data = gson.fromJson(body, Map::class.java)
                    val key = data["key"] as? String ?: ""

                    val success = when (key.lowercase()) {
                        "back" -> PulsarAccessibilityService.performBack()
                        "home" -> PulsarAccessibilityService.performHome()
                        "recents" -> PulsarAccessibilityService.performRecents()
                        "notifications" -> PulsarAccessibilityService.performNotifications()
                        else -> false
                    }

                    val respJson = gson.toJson(mapOf("success" to success))
                    val resp = "HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nContent-Type: application/json\r\nContent-Length: ${respJson.length}\r\n\r\n$respJson"
                    out.write(resp.toByteArray())
                    out.flush()
                    socket.close()
                }
                path == "/control/launch" && method.equals("POST", ignoreCase = true) -> {
                    val charArray = CharArray(contentLength)
                    reader.read(charArray, 0, contentLength)
                    val body = String(charArray)
                    val data = gson.fromJson(body, Map::class.java)
                    val pkg = data["package"] as? String ?: ""

                    val success = if (pkg.isNotBlank()) {
                        PulsarAccessibilityService.launchApp(this@PhoneStreamService, pkg)
                    } else false

                    val respJson = gson.toJson(mapOf("success" to success))
                    val resp = "HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nContent-Type: application/json\r\nContent-Length: ${respJson.length}\r\n\r\n$respJson"
                    out.write(resp.toByteArray())
                    out.flush()
                    socket.close()
                }
                path == "/apps" && method.equals("GET", ignoreCase = true) -> {
                    val pm = packageManager
                    val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                        addCategory(Intent.CATEGORY_LAUNCHER)
                    }
                    val resolveInfos = pm.queryIntentActivities(mainIntent, 0)
                    val appsList = resolveInfos.map {
                        mapOf(
                            "package" to it.activityInfo.packageName,
                            "name" to it.loadLabel(pm).toString()
                        )
                    }.distinctBy { it["package"] }
                    val respJson = gson.toJson(mapOf("apps" to appsList))
                    val bytes = respJson.toByteArray()
                    val resp = "HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n\r\n$respJson"
                    out.write(resp.toByteArray())
                    out.flush()
                    socket.close()
                }
                path.startsWith("/icon") && method.equals("GET", ignoreCase = true) -> {
                    val pkg = if (path.contains("?pkg=")) {
                        path.substringAfter("?pkg=").substringBefore("&")
                    } else {
                        path.removePrefix("/icon/").removePrefix("/icon?pkg=").substringBefore("?")
                    }
                    try {
                        val pm = packageManager
                        val iconDrawable = pm.getApplicationIcon(pkg)
                        val bitmap = drawableToBitmap(iconDrawable)
                        val stream = ByteArrayOutputStream()
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
                        val bytes = stream.toByteArray()
                        val header = "HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nContent-Type: image/png\r\nContent-Length: ${bytes.size}\r\n\r\n"
                        out.write(header.toByteArray())
                        out.write(bytes)
                        out.flush()
                    } catch (e: Exception) {
                        val resp = "HTTP/1.1 404 Not Found\r\n\r\n"
                        out.write(resp.toByteArray())
                        out.flush()
                    }
                    socket.close()
                }
                else -> {
                    val resp = "HTTP/1.1 404 Not Found\r\n\r\n"
                    out.write(resp.toByteArray())
                    out.flush()
                    socket.close()
                }
            }
        } catch (e: Exception) {
            // Socket closed or disconnected
        }
    }

    private fun registerWithPcBridge() {
        serviceScope.launch {
            val cfg = PulsarPhoneApp.instance.getConfig()
            if (cfg.pcIp.isBlank()) return@launch

            val localIp = getDeviceIpAddress()
            val deviceId = getUniqueDeviceId(this@PhoneStreamService)
            val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}"
            val token = cfg.token
            val tokenParam = if (token.isNotBlank()) "?token=$token" else ""

            val payload = mapOf(
                "deviceId" to deviceId,
                "deviceName" to deviceName,
                "phoneIp" to localIp,
                "streamUrl" to "http://$localIp:$STREAM_PORT/stream/screen.mjpeg$tokenParam",
                "controlUrl" to "http://$localIp:$STREAM_PORT/control$tokenParam",
                "infoUrl" to "http://$localIp:$STREAM_PORT/stream/info$tokenParam",
                "width" to screenWidth,
                "height" to screenHeight
            )
            val jsonStr = gson.toJson(payload)

            try {
                val url = "${PulsarApiClient.getBaseUrl()}/api/stream/phone-to-pc/register"
                val req = Request.Builder()
                    .url(url)
                    .post(jsonStr.toRequestBody("application/json".toMediaType()))
                    .build()
                PulsarApiClient.client.newCall(req).execute().close()
                Log.i(TAG, "Successfully registered phone stream with PC bridge: $deviceName ($deviceId)")
            } catch (e: Exception) {
                Log.w(TAG, "Could not notify PC bridge about stream registration: ${e.message}")
            }
        }
    }

    private fun unregisterWithPcBridge() {
        val cfg = PulsarPhoneApp.instance.getConfig()
        if (cfg.pcIp.isBlank()) return

        serviceScope.launch {
            try {
                val deviceId = getUniqueDeviceId(this@PhoneStreamService)
                val payload = mapOf("deviceId" to deviceId)
                val jsonStr = gson.toJson(payload)
                val url = "${PulsarApiClient.getBaseUrl()}/api/stream/phone-to-pc/unregister"
                val req = Request.Builder()
                    .url(url)
                    .post(jsonStr.toRequestBody("application/json".toMediaType()))
                    .build()
                PulsarApiClient.client.newCall(req).execute().close()
            } catch (e: Exception) {
                // Ignore during shutdown
            }
        }
    }

    private fun stopStreaming() {
        isRunning = false
        unregisterWithPcBridge()

        try {
            virtualDisplay?.release()
            virtualDisplay = null
        } catch (e: Exception) {}

        try {
            imageReader?.close()
            imageReader = null
        } catch (e: Exception) {}

        try {
            imageThread?.quitSafely()
            imageThread = null
            imageHandler = null
        } catch (e: Exception) {}

        try {
            mediaProjection?.stop()
            mediaProjection = null
        } catch (e: Exception) {}

        try {
            displayListener?.let {
                val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                dm.unregisterDisplayListener(it)
            }
            displayListener = null
        } catch (e: Exception) {}

        try {
            audioRecord?.stop()
            audioRecord?.release()
            audioRecord = null
        } catch (e: Exception) {}

        synchronized(audioClientStreams) {
            for (out in audioClientStreams) {
                try { out.close() } catch (e: Exception) {}
            }
            audioClientStreams.clear()
        }

        synchronized(clientStreams) {
            for (out in clientStreams) {
                try { out.close() } catch (e: Exception) {}
            }
            clientStreams.clear()
        }

        try {
            serverSocket?.close()
            serverSocket = null
        } catch (e: Exception) {}

        if (activeInstance == this) {
            activeInstance = null
        }
        serviceScope.cancel()
    }

    private fun drawableToBitmap(drawable: Drawable): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return drawable.bitmap
        }
        val width = if (drawable.intrinsicWidth > 0) drawable.intrinsicWidth else 96
        val height = if (drawable.intrinsicHeight > 0) drawable.intrinsicHeight else 96
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }

    override fun onDestroy() {
        stopStreaming()
        super.onDestroy()
    }

    private fun getDeviceIpAddress(): String {
        try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val intf = interfaces.nextElement()
                val addrs = intf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                        return addr.hostAddress ?: "127.0.0.1"
                    }
                }
            }
        } catch (e: Exception) {}
        return "127.0.0.1"
    }

    companion object {
        private const val TAG = "PhoneStreamService"
        private const val CHANNEL_ID = "pulsar_screen_stream"
        private const val NOTIFICATION_ID = 2024
        const val STREAM_PORT = 53319

        const val ACTION_START = "es.inled.pulsarphone.action.START_STREAM"
        const val ACTION_STOP = "es.inled.pulsarphone.action.STOP_STREAM"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        @Volatile private var activeInstance: PhoneStreamService? = null

        fun isStreaming(): Boolean = activeInstance != null && activeInstance?.isRunning == true

        fun getUniqueDeviceId(context: Context): String {
            val sp = context.getSharedPreferences("device_identity", Context.MODE_PRIVATE)
            var id = sp.getString("unique_device_id", null)
            if (id.isNullOrBlank()) {
                id = "phone-" + UUID.randomUUID().toString().substring(0, 8)
                sp.edit().putString("unique_device_id", id).apply()
            }
            return id
        }

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, PhoneStreamService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, PhoneStreamService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}

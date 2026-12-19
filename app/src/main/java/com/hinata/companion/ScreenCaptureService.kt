package com.hinata.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Base64
import java.io.ByteArrayOutputStream

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.hinata.companion.SCREEN_START"
        const val ACTION_STOP = "com.hinata.companion.SCREEN_STOP"
        const val ACTION_SCREEN_FRAME = "com.hinata.companion.SCREEN_FRAME"
        const val ACTION_SCREEN_STOPPED = "com.hinata.companion.SCREEN_STOPPED"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"

        private const val CHANNEL_ID = "hinata_screen_share"
        private const val NOTIFICATION_ID = 4040
        private const val FRAME_INTERVAL_MS = 350L
        private const val MAX_FRAME_DIM = 960
        private const val JPEG_QUALITY = 60

        @Volatile var isRunning: Boolean = false
            private set

        @Volatile var latestFrame: String? = null
            private set

        @Volatile var latestFrameWidth: Int = 0
            private set

        @Volatile var latestFrameHeight: Int = 0
            private set
    }

    private var mediaProjection: MediaProjection? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    @Volatile private var lastFrameTime = 0L
    @Volatile private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_START) {
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
            val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_DATA)
            }
            if (data != null) {
                startCapture(resultCode, data)
            } else {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Hinata Screen Share",
                NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "Shows while Hinata is sharing the screen"
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ACTION_STOP
        }
        val stopFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val stopPendingIntent = PendingIntent.getService(this, 1, stopIntent, stopFlags)

        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("Hinata screen sharing")
            .setContentText("Live screen sharing is active")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPendingIntent)
            .build()
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        if (mediaProjection != null) return
        stopping = false

        val notification = createNotification()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: SecurityException) {
            stopCapture()
            return
        }

        val metrics = resources.displayMetrics
        val fullWidth = metrics.widthPixels.coerceAtLeast(1)
        val fullHeight = metrics.heightPixels.coerceAtLeast(1)
        val scale = (MAX_FRAME_DIM.toFloat() / maxOf(fullWidth, fullHeight)).coerceAtMost(1f)
        val width = (fullWidth * scale).toInt().coerceAtLeast(1)
        val height = (fullHeight * scale).toInt().coerceAtLeast(1)
        val density = metrics.densityDpi

        val thread = HandlerThread("HinataScreenCapture").apply { start() }
        val handler = Handler(thread.looper)
        captureThread = thread
        captureHandler = handler

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            projectionManager.getMediaProjection(resultCode, data)
        } catch (_: SecurityException) {
            null
        }
        if (projection == null) {
            stopCapture()
            return
        }
        mediaProjection = projection
        isRunning = true

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopCapture()
            }
        }, handler)

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ r ->
            if (stopping) return@setOnImageAvailableListener
            val image = try {
                r.acquireLatestImage()
            } catch (_: IllegalStateException) {
                null
            } ?: return@setOnImageAvailableListener

            val now = System.currentTimeMillis()
            if (now - lastFrameTime < FRAME_INTERVAL_MS) {
                image.close()
                return@setOnImageAvailableListener
            }
            lastFrameTime = now

            try {
                val bitmap = imageToBitmap(image)
                if (bitmap != null) {
                    val output = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
                    latestFrameWidth = bitmap.width
                    latestFrameHeight = bitmap.height
                    latestFrame = Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
                    bitmap.recycle()
                    // Signal only — avoid putting large base64 strings into Intent extras (Binder limit).
                    sendBroadcast(Intent(ACTION_SCREEN_FRAME).setPackage(packageName))
                }
            } catch (_: Exception) {
            } finally {
                image.close()
            }
        }, handler)

        try {
            virtualDisplay = projection.createVirtualDisplay(
                "HinataScreenShare",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )
        } catch (_: SecurityException) {
            stopCapture()
        }
    }

    private fun imageToBitmap(image: android.media.Image): Bitmap? {
        val width = image.width
        val height = image.height
        val plane = image.planes[0]
        val buffer = plane.buffer
        buffer.rewind()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width
        if (pixelStride <= 0 || rowPadding < 0) return null

        val paddedWidth = width + rowPadding / pixelStride
        val neededBytes = paddedWidth * height * 4
        if (buffer.remaining() >= neededBytes) {
            val paddedBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            paddedBitmap.copyPixelsFromBuffer(buffer)
            if (paddedWidth == width) return paddedBitmap
            val cropped = Bitmap.createBitmap(paddedBitmap, 0, 0, width, height)
            paddedBitmap.recycle()
            return cropped
        }

        // Fallback when ImageReader omits trailing padding bytes on the last row.
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val rowOffset = y * rowStride
            for (x in 0 until width) {
                val offset = rowOffset + x * pixelStride
                if (offset + 3 >= buffer.limit()) break
                val r = buffer.get(offset).toInt() and 0xff
                val g = buffer.get(offset + 1).toInt() and 0xff
                val b = buffer.get(offset + 2).toInt() and 0xff
                val a = buffer.get(offset + 3).toInt() and 0xff
                pixels[y * width + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun stopCapture() {
        if (stopping) return
        stopping = true
        isRunning = false
        latestFrame = null
        latestFrameWidth = 0
        latestFrameHeight = 0

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        val projection = mediaProjection
        mediaProjection = null
        try {
            projection?.stop()
        } catch (_: Exception) {
        }

        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null

        sendBroadcast(Intent(ACTION_SCREEN_STOPPED).setPackage(packageName))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }
}

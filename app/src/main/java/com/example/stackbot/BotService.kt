package com.example.stackbot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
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

class BotService : Service() {
    companion object { const val STOP = "stop" }

    private var proj: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var ht: HandlerThread? = null
    private var closed = false

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        if (i?.action == STOP) { shutdown(); return START_NOT_STICKY }
        startFg()

        val code = i?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data = i?.getParcelableExtra<Intent>("data")
        if (data == null) { shutdown(); return START_NOT_STICKY }

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = mpm.getMediaProjection(code, data)
        proj = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { shutdown() }
        }, null)

        val thread = HandlerThread("stackbot").also { it.start() }
        ht = thread
        val handler = Handler(thread.looper)

        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        val brain = Brain(handler) {
            TapService.inst?.tap(w / 2f, h * 0.75f)
        }
        // Live status in the notification so you can see what the bot sees.
        val ticker = object : Runnable {
            override fun run() {
                if (closed) return
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(1, buildNotification(brain.status))
                handler.postDelayed(this, 700)
            }
        }
        handler.postDelayed(ticker, 700)

        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = r
        vd = p.createVirtualDisplay(
            "stackbot", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
        )

        // 3 second head start so you can switch to the game.
        handler.postDelayed({
            r.setOnImageAvailableListener({ rd ->
                val img = rd.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val pl = img.planes[0]
                    brain.process(pl.buffer, pl.rowStride, w, h)
                } catch (e: Exception) {
                    // ignore a bad frame
                } finally {
                    img.close()
                }
            }, handler)
        }, 3000)

        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("bot", "StackBot", NotificationManager.IMPORTANCE_LOW)
        )
        val n = buildNotification("starting...")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getService(
            this, 0, Intent(this, BotService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        return Notification.Builder(this, "bot")
            .setContentTitle("StackBot")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_media_play)
            .addAction(android.R.drawable.ic_media_pause, "Stop", pi)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun shutdown() {
        if (closed) return
        closed = true
        reader?.setOnImageAvailableListener(null, null)
        vd?.release()
        reader?.close()
        proj?.stop()
        ht?.quitSafely()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { shutdown(); super.onDestroy() }
}

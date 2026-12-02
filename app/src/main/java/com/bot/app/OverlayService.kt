package com.bot.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.nio.ByteBuffer
import kotlin.random.Random

class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private val views = ArrayList<View>()
    private val lockable = ArrayList<Pair<View, WindowManager.LayoutParams>>()
    private lateinit var lockBtn: TextView
    private lateinit var startBtn: TextView
    private lateinit var testBtn: TextView
    private lateinit var thrText: TextView
    private lateinit var status: TextView
    private lateinit var m1: View
    private lateinit var m2: View
    private lateinit var scanBox: View

    private var locked = false
    private var running = false
    private var step = 0
    private var closing = false
    private val handler = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var capW = 0
    private var capH = 0

    @Volatile private var detecting = false
    @Volatile private var threshold = 12
    @Volatile private var baseline: IntArray? = null
    @Volatile private var baseAt = 0L
    private var rl = 0
    private var rt = 0
    private var rr = 0
    private var rb = 0
    private var lastUi = 0L

    private val loop = object : Runnable {
        override fun run() {
            if (!running) return
            val svc = BotAccessibilityService.instance
            if (svc == null) {
                stopBot()
                Toast.makeText(this@OverlayService, "Erişilebilirlik kapalı", Toast.LENGTH_SHORT).show()
                return
            }
            var next = 1000L
            when (step) {
                0 -> { tapAt(m1); next = 1000L }
                1 -> { tapAt(m2); next = 8000L }
                2 -> { tapAt(m2); next = 3000L }
            }
            step = (step + 1) % 3
            handler.postDelayed(this, next)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        scanBox = addScanBox()
        m1 = addMarker("1", Color.parseColor("#EEEDFE"), Color.parseColor("#534AB7"), 200, 900)
        m2 = addMarker("2", Color.parseColor("#FAECE7"), Color.parseColor("#993C1D"), 500, 900)
        addBar()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (projection == null && intent != null) {
            startAsForeground()
            val code = intent.getIntExtra("code", 0)
            val data = intent.getParcelableExtra<Intent>("data")
            if (data != null) {
                val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val mp = mpm.getMediaProjection(code, data)
                mp.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        if (!closing) handler.post { stopSelf() }
                    }
                }, handler)
                projection = mp
            }
        }
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("bot", "Bot", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, "bot")
            .setContentTitle("Bot çalışıyor")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    override fun onDestroy() {
        closing = true
        running = false
        detecting = false
        handler.removeCallbacksAndMessages(null)
        try { vd?.release() } catch (e: Exception) { }
        try { reader?.close() } catch (e: Exception) { }
        try { projection?.stop() } catch (e: Exception) { }
        thread?.quitSafely()
        for (v in views) {
            try { wm.removeView(v) } catch (e: Exception) { }
        }
        views.clear()
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ---------- Yakalama ve algılama ----------

    private fun ensureCapture(): Boolean {
        val mp = projection ?: return false
        val dm = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(dm)
        val w = dm.widthPixels / 2
        val h = dm.heightPixels / 2
        if (vd != null) return w == capW && h == capH
        capW = w
        capH = h
        val t = HandlerThread("cap")
        t.start()
        thread = t
        val rd = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        reader = rd
        rd.setOnImageAvailableListener({ r -> onFrame(r) }, Handler(t.looper))
        vd = mp.createVirtualDisplay(
            "cap", capW, capH, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            rd.surface, null, null
        )
        return true
    }

    private fun startTest() {
        if (projection == null) {
            status.text = "Ekran kaydı yok"
            return
        }
        if (!ensureCapture()) {
            status.text = "Ekran yönü değişti, katmanı kapatıp aç"
            return
        }
        if (!locked) setLocked(true)
        val loc = IntArray(2)
        scanBox.getLocationOnScreen(loc)
        rl = maxOf(0, loc[0] / 2)
        rt = maxOf(0, loc[1] / 2)
        rr = minOf(capW, (loc[0] + scanBox.width) / 2)
        rb = minOf(capH, (loc[1] + scanBox.height) / 2)
        if (rr - rl < 4 || rb - rt < 4) {
            status.text = "Kutu ekran dışında"
            return
        }
        baseline = null
        baseAt = SystemClock.uptimeMillis() + 1000
        detecting = true
        testBtn.text = "Test dur"
        status.text = "Referans alınıyor..."
    }

    private fun stopTest() {
        detecting = false
        baseline = null
        testBtn.text = "Test"
        status.setTextColor(Color.parseColor("#2C2C2A"))
        status.text = "Hazır"
    }

    private fun sample(buf: ByteBuffer, ps: Int, rs: Int): IntArray {
        val w = (rr - rl + 1) / 2
        val h = (rb - rt + 1) / 2
        val out = IntArray(w * h)
        var i = 0
        var y = rt
        while (y < rb) {
            var x = rl
            while (x < rr) {
                val off = y * rs + x * ps
                val r = buf.get(off).toInt() and 0xFF
                val g = buf.get(off + 1).toInt() and 0xFF
                val b = buf.get(off + 2).toInt() and 0xFF
                if (i

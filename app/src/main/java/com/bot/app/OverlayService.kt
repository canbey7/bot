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

    // ---- 5. adim ayarlari (ms) ----
    @Volatile private var waitMin = 2500L
    @Volatile private var waitMax = 5500L
    private val timeoutMs = 40000L
    private val afterPullMs = 3000L
    private val baseDelayMs = 1500L
    private val needFrames = 2
    private val maxCasts = 0   // 0 = sinirsiz

    @Volatile private var hitFrames = 0
    @Volatile private var bubbleAt = 0L
    private var waitStart = 0L
    private var casts = 0

    // ---- yem yenileme ----
    private val rk = ArrayList<View>()
    private val refreshMarkers = ArrayList<Pair<View, WindowManager.LayoutParams>>()
    private var showRefresh = false
    private var refreshing = false
    private var autoRestock = false
    private val buyCount = 30
    private var baitLeft = 30
    private lateinit var baitTxt: TextView

    private fun rnd(a: Long, b: Long): Long {
        return Random.nextLong(a, b + 1)
    }

    private fun castCycle() {
        if (!running) return
        if (BotAccessibilityService.instance == null) {
            stopBot()
            Toast.makeText(this, "Erişilebilirlik kapalı", Toast.LENGTH_SHORT).show()
            return
        }
        if (maxCasts > 0 && casts >= maxCasts) {
            stopBot()
            status.text = "Bitti: " + casts + " atış"
            return
        }
        if (baitLeft <= 0) {
            if (autoRestock) {
                baitLeft = buyCount
                baitTxt.text = baitLeft.toString()
                refreshing = true
                status.text = "Yem yenileniyor..."
                runRestock {
                    handler.postDelayed({ castCycle() }, 1000L)
                }
            } else {
                stopBot()
                status.text = "Yem bitti"
            }
            return
        }
        tapAt(m1)
        handler.postDelayed({ throwLine() }, rnd(800L, 1400L))
    }

    private fun throwLine() {
        if (!running) return
        if (baitLeft > 0) baitLeft--
        baitTxt.text = baitLeft.toString()
        tapAt(m2)
        baseline = null
        bubbleAt = 0L
        hitFrames = 0
        waitStart = SystemClock.uptimeMillis()
        baseAt = waitStart + baseDelayMs
        detecting = true
        handler.postDelayed(poll, 100L)
    }

    private fun pullLine() {
        if (!running) return
        tapAt(m2)
        casts++
        handler.postDelayed({ castCycle() }, afterPullMs + rnd(0L, 800L))
    }

    private val poll = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.uptimeMillis()
            val b = bubbleAt
            if (b != 0L) {
                detecting = false
                val wait = rnd(waitMin, waitMax)
                val delay = maxOf(0L, b + wait - now)
                handler.postDelayed({ pullLine() }, delay)
                return
            }
            if (now - waitStart > timeoutMs) {
                detecting = false
                status.text = "Zaman aşımı, yem takılıp yeniden atılıyor"
                handler.postDelayed({ castCycle() }, rnd(800L, 1400L))
                return
            }
            handler.postDelayed(this, 50L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
        val sp = getSharedPreferences("bot", MODE_PRIVATE)
        waitMin = sp.getLong("wmin", 2500L).coerceIn(1000L, 5500L)
        waitMax = sp.getLong("wmax", 5500L).coerceIn(1000L, 5500L)
        if (waitMin > waitMax) waitMin = waitMax
        scanBox = addScanBox()
        m1 = addMarker("1", Color.parseColor("#EEEDFE"), Color.parseColor("#534AB7"), 200, 900)
        m2 = addMarker("2", Color.parseColor("#FAECE7"), Color.parseColor("#993C1D"), 500, 900)
        val labels = listOf("A", "B", "C", "D", "E", "F", "G")
        for (i in labels.indices) {
            val v = addMarker(
                labels[i],
                Color.parseColor("#EEEDFE"),
                Color.parseColor("#534AB7"),
                60 + (i % 4) * 150,
                250 + (i / 4) * 160
            )
            rk.add(v)
            refreshMarkers.add(lockable[lockable.size - 1])
        }
        for (item in refreshMarkers) {
            applyState(item.first, item.second)
        }
        addBar()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (projection == null && intent != null) {
            startAsForeground()
            val code = intent.getIntExtra("code", 0)
            val data = intent.getParcelableExtra<Intent>("data")
            if (data != null) {
                val mpm = getSystemService(MediaProjectionManager::class.java)
                val mp = mpm.getMediaProjection(code, data)
                mp.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        if (!closing) {
                            handler.post { stopSelf() }
                        }
                    }
                }, handler)
                projection = mp
            }
        }
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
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

    private fun dp(v: Int): Int {
        return (v * resources.displayMetrics.density).toInt()
    }

    // ---------- Yakalama ve algılama ----------

    private fun ensureCapture(): Boolean {
        val mp = projection ?: return false
        val dm = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(dm)
        val w = dm.widthPixels / 2
        val h = dm.heightPixels / 2
        if (vd != null) {
            return (w == capW) && (h == capH)
        }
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

    private fun prepareRegion(): Boolean {
        if (projection == null) {
            status.text = "Ekran kaydı yok"
            return false
        }
        if (!ensureCapture()) {
            status.text = "Ekran yönü değişti, katmanı kapatıp aç"
            return false
        }
        if (!locked) setLocked(true)
        val loc = IntArray(2)
        scanBox.getLocationOnScreen(loc)
        rl = maxOf(0, loc[0] / 2)
        rt = maxOf(0, loc[1] / 2)
        rr = minOf(capW, (loc[0] + scanBox.width) / 2)
        rb = minOf(capH, (loc[1] + scanBox.height) / 2)
        val bw = rr - rl
        val bh = rb - rt
        if (bw <= 4 || bh <= 4) {
            status.text = "Kutu ekran dışında"
            return false
        }
        return true
    }

    private fun startTest() {
        if (running) return
        if (!prepareRegion()) return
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
        for (y in rt until rb step 2) {
            for (x in rl until rr step 2) {
                val off = y * rs + x * ps
                val r = buf.get(off).toInt() and 0xFF
                val g = buf.get(off + 1).toInt() and 0xFF
                val b = buf.get(off + 2).toInt() and 0xFF
                if (i in out.indices) {
                    out[i] = (r + g + b) / 3
                }
                i++
            }
        }
        return out
    }

    private fun postStatus(t: String, hit: Boolean) {
        handler.post {
            status.text = t
            if (hit) {
                status.setTextColor(Color.parseColor("#A32D2D"))
            } else {
                status.setTextColor(Color.parseColor("#2C2C2A"))
            }
        }
    }

    private fun onFrame(r: ImageReader) {
        val img = r.acquireLatestImage() ?: return
        try {
            if (!detecting) return
            val plane = img.planes[0]
            val cur = sample(plane.buffer, plane.pixelStride, plane.rowStride)
            val now = SystemClock.uptimeMillis()
            val base = baseline
            if (base == null) {
                if (now >= baseAt) {
                    baseline = cur
                    postStatus("Referans alındı", false)
                }
                return
            }
            if (base.size != cur.size) return
            var sum = 0L
            for (i in cur.indices) {
                sum += Math.abs(cur[i] - base[i])
            }
            val diff = sum.toFloat() / cur.size
            val hit = diff >= threshold
            if (running) {
                if (hit) {
                    hitFrames++
                    if (hitFrames >= needFrames && bubbleAt == 0L) {
                        bubbleAt = now
                    }
                } else {
                    hitFrames = 0
                }
            }
            if (now - lastUi > 120) {
                lastUi = now
                val pre = if (running) "#" + casts + " Y" + baitLeft + " " else ""
                val t = pre + "Fark " + "%.1f".format(diff) + " / " + threshold + (if (hit) "  ALGILANDI" else "")
                postStatus(t, hit)
            }
        } finally {
            img.close()
        }
    }

    // ---------- Dokunma döngüsü (3. adım) ----------

    private fun tapAt(v: View) {
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        val x = loc[0] + v.width / 2f + Random.nextInt(-5, 6)
        val y = loc[1] + v.height / 2f + Random.nextInt(-5, 6)
        BotAccessibilityService.instance?.tap(x, y)
    }

    private fun startBot() {
        if (BotAccessibilityService.instance == null) {
            Toast.makeText(this, "Önce erişilebilirliği aç", Toast.LENGTH_LONG).show()
            return
        }
        if (detecting) stopTest()
        if (refreshing) return
        if (!prepareRegion()) return
        hideRefresh()
        running = true
        casts = 0
        startBtn.text = "Durdur"
        castCycle()
    }

    private fun stopBot() {
        running = false
        refreshing = false
        detecting = false
        handler.removeCallbacksAndMessages(null)
        startBtn.text = "Başlat"
    }

    // ---------- Arayüz ----------

    private fun params(w: Int, h: Int, x: Int, y: Int): WindowManager.LayoutParams {
        val p = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        p.gravity = Gravity.TOP or Gravity.START
        p.x = x
        p.y = y
        p.alpha = 0.7f
        return p
    }

    private fun makeDraggable(touch: View, target: View, p: WindowManager.LayoutParams) {
        var sx = 0f
        var sy = 0f
        var ox = 0
        var oy = 0
        touch.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_DOWN) {
                sx = e.rawX
                sy = e.rawY
                ox = p.x
                oy = p.y
            } else if (e.action == MotionEvent.ACTION_MOVE) {
                p.x = ox + (e.rawX - sx).toInt()
                p.y = oy + (e.rawY - sy).toInt()
                wm.updateViewLayout(target, p)
            }
            true
        }
    }

    private fun addMarker(label: String, fill: Int, stroke: Int, x: Int, y: Int): View {
        val size = dp(44)
        val tv = TextView(this)
        tv.text = label
        tv.textSize = 16f
        tv.gravity = Gravity.CENTER
        tv.setTextColor(Color.BLACK)
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.OVAL
        bg.setColor(fill)
        bg.setStroke(dp(2), stroke)
        tv.background = bg
        val p = params(size, size, x, y)
        makeDraggable(tv, tv, p)
        wm.addView(tv, p)
        views.add(tv)
        lockable.add(Pair(tv, p))
        return tv
    }

    private fun addScanBox(): View {
        val box = FrameLayout(this)
        val bg = GradientDrawable()
        bg.setColor(Color.TRANSPARENT)
        bg.setStroke(dp(2), Color.parseColor("#0C447C"), dp(8).toFloat(), dp(4).toFloat())
        box.background = bg
        val p = params(dp(90), dp(70), 300, 400)

        val handle = TextView(this)
        handle.text = "+"
        handle.gravity = Gravity.CENTER
        handle.setTextColor(Color.WHITE)
        handle.setBackgroundColor(Color.parseColor("#0C447C"))
        box.addView(handle, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.BOTTOM or Gravity.END))

        var sx = 0f
        var sy = 0f
        var ow = 0
        var oh = 0
        handle.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_DOWN) {
                sx = e.rawX
                sy = e.rawY
                ow = p.width
                oh = p.height
            } else if (e.action == MotionEvent.ACTION_MOVE) {
                p.width = maxOf(dp(40), ow + (e.rawX - sx).toInt())
                p.height = maxOf(dp(40), oh + (e.rawY - sy).toInt())
                wm.updateViewLayout(box, p)
            }
            true
        }

        makeDraggable(box, box, p)
        wm.addView(box, p)
        views.add(box)
        lockable.add(Pair(box, p))
        return box
    }

    private fun isRefresh(v: View): Boolean {
        for (r in refreshMarkers) {
            if (r.first === v) return true
        }
        return false
    }

    private fun applyState(v: View, p: WindowManager.LayoutParams) {
        val hidden = isRefresh(v) && !showRefresh
        if (locked || hidden) {
            p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            p.flags = p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        if (hidden) {
            p.alpha = 0f
        } else {
            p.alpha = 0.7f
        }
        wm.updateViewLayout(v, p)
    }

    private fun setLocked(on: Boolean) {
        locked = on
        for (item in lockable) {
            applyState(item.first, item.second)
        }
        lockBtn.text = if (on) "Kilidi aç" else "Kilitle"
    }

    private fun toggleRefreshMarkers() {
        if (running || refreshing) return
        showRefresh = !showRefresh
        if (showRefresh && locked) {
            setLocked(false)
        } else {
            for (item in lockable) {
                applyState(item.first, item.second)
            }
        }
    }

    private fun hideRefresh() {
        if (showRefresh) {
            showRefresh = false
            for (item in lockable) {
                applyState(item.first, item.second)
            }
        }
    }

    private fun runRestock(onDone: () -> Unit) {
        val seq = ArrayList<View>()
        seq.add(rk[0])
        seq.add(rk[1])
        seq.add(rk[2])
        seq.add(rk[3])
        seq.add(rk[4])
        seq.add(m1)
        seq.add(rk[5])
        seq.add(rk[6])
        restockStep(seq, 0, onDone)
    }

    private fun restockStep(seq: ArrayList<View>, i: Int, onDone: () -> Unit) {
        if (!refreshing) return
        if (i >= seq.size) {
            refreshing = false
            onDone()
            return
        }
        tapAt(seq[i])
        handler.postDelayed({ restockStep(seq, i + 1, onDone) }, rnd(1000L, 1500L))
    }

    private fun restockNow() {
        if (running || refreshing) return
        if (BotAccessibilityService.instance == null) {
            Toast.makeText(this, "Önce erişilebilirliği aç", Toast.LENGTH_LONG).show()
            return
        }
        if (!locked) setLocked(true)
        hideRefresh()
        refreshing = true
        status.text = "Yem yenileniyor..."
        runRestock {
            baitLeft = buyCount
            baitTxt.text = baitLeft.toString()
            status.text = "Yenileme bitti"
        }
    }

    private fun stopRestock() {
        refreshing = false
        handler.removeCallbacksAndMessages(null)
        status.text = "Yenileme durduruldu"
    }

    private fun sec(ms: Long): String {
        return "%.1f".format(ms / 1000.0)
    }

    private fun saveWait() {
        val sp = getSharedPreferences("bot", MODE_PRIVATE)
        sp.edit().putLong("wmin", waitMin).putLong("wmax", waitMax).apply()
    }

    private fun barButton(t: String): TextView {
        val b = TextView(this)
        b.text = t
        b.textSize = 14f
        b.setTextColor(Color.parseColor("#2C2C2A"))
        b.setPadding(dp(10), dp(6), dp(10), dp(6))
        return b
    }

    private fun addBar() {
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.VERTICAL
        bar.setBackgroundColor(Color.parseColor("#F1EFE8"))
        bar.setPadding(dp(6), dp(4), dp(6), dp(4))

        val row1 = LinearLayout(this)
        row1.orientation = LinearLayout.HORIZONTAL
        row1.gravity = Gravity.CENTER_VERTICAL

        val row2 = LinearLayout(this)
        row2.orientation = LinearLayout.HORIZONTAL
        row2.gravity = Gravity.CENTER_VERTICAL

        val grip = barButton("≡")
        lockBtn = barButton("Kilitle")
        startBtn = barButton("Başlat")
        val close = barButton("Kapat")

        testBtn = barButton("Test")
        val minus = barButton("−")
        thrText = barButton("Eşik " + threshold)
        val plus = barButton("+")
        status = barButton("Hazır")
        status.textSize = 12f
        status.minWidth = dp(150)

        lockBtn.setOnClickListener {
            if (running) stopBot()
            if (detecting) stopTest()
            setLocked(!locked)
        }
        startBtn.setOnClickListener {
            if (refreshing && !running) {
                stopRestock()
            } else if (running) {
                stopBot()
            } else {
                startBot()
            }
        }
        close.setOnClickListener { stopSelf() }

        testBtn.setOnClickListener {
            if (detecting) stopTest() else startTest()
        }
        minus.setOnClickListener {
            threshold = maxOf(1, threshold - 2)
            thrText.text = "Eşik " + threshold
        }
        plus.setOnClickListener {
            threshold = minOf(100, threshold + 2)
            thrText.text = "Eşik " + threshold
        }

        val row3 = LinearLayout(this)
        row3.orientation = LinearLayout.HORIZONTAL
        row3.gravity = Gravity.CENTER_VERTICAL

        val waitLbl = barButton("Bekle")
        val minLbl = barButton("Min")
        val minMinus = barButton("−")
        val minTxt = barButton(sec(waitMin))
        val minPlus = barButton("+")
        val maxLbl = barButton("Maks")
        val maxMinus = barButton("−")
        val maxTxt = barButton(sec(waitMax))
        val maxPlus = barButton("+")
        for (tv in listOf(waitLbl, minLbl, minMinus, minTxt, minPlus, maxLbl, maxMinus, maxTxt, maxPlus)) {
            tv.setPadding(dp(5), dp(6), dp(5), dp(6))
        }

        minMinus.setOnClickListener {
            waitMin = maxOf(1000L, waitMin - 500L)
            minTxt.text = sec(waitMin)
            saveWait()
        }
        minPlus.setOnClickListener {
            waitMin = minOf(waitMax, waitMin + 500L)
            minTxt.text = sec(waitMin)
            saveWait()
        }
        maxMinus.setOnClickListener {
            waitMax = maxOf(waitMin, waitMax - 500L)
            maxTxt.text = sec(waitMax)
            saveWait()
        }
        maxPlus.setOnClickListener {
            waitMax = minOf(5500L, waitMax + 500L)
            maxTxt.text = sec(waitMax)
            saveWait()
        }

        val row4 = LinearLayout(this)
        row4.orientation = LinearLayout.HORIZONTAL
        row4.gravity = Gravity.CENTER_VERTICAL

        val baitLbl = barButton("Yem")
        val baitMinus = barButton("−")
        baitTxt = barButton(baitLeft.toString())
        val baitPlus = barButton("+")
        val restockBtn = barButton("Yenile")
        val setupBtn = barButton("Yem ayarı")
        val autoBtn = barButton("Oto: Kapalı")
        for (tv in listOf(baitLbl, baitMinus, baitTxt, baitPlus, restockBtn, setupBtn, autoBtn)) {
            tv.setPadding(dp(5), dp(6), dp(5), dp(6))
        }

        baitMinus.setOnClickListener {
            if (baitLeft > 0) baitLeft--
            baitTxt.text = baitLeft.toString()
        }
        baitPlus.setOnClickListener {
            if (baitLeft < 99) baitLeft++
            baitTxt.text = baitLeft.toString()
        }
        restockBtn.setOnClickListener { restockNow() }
        setupBtn.setOnClickListener { toggleRefreshMarkers() }
        autoBtn.setOnClickListener {
            autoRestock = !autoRestock
            autoBtn.text = if (autoRestock) "Oto: Açık" else "Oto: Kapalı"
        }

        row1.addView(grip)
        row1.addView(lockBtn)
        row1.addView(startBtn)
        row1.addView(close)

        row2.addView(testBtn)
        row2.addView(minus)
        row2.addView(thrText)
        row2.addView(plus)
        row2.addView(status)

        row3.addView(waitLbl)
        row3.addView(minLbl)
        row3.addView(minMinus)
        row3.addView(minTxt)
        row3.addView(minPlus)
        row3.addView(maxLbl)
        row3.addView(maxMinus)
        row3.addView(maxTxt)
        row3.addView(maxPlus)

        bar.addView(row1)
        bar.addView(row2)
        row4.addView(baitLbl)
        row4.addView(baitMinus)
        row4.addView(baitTxt)
        row4.addView(baitPlus)
        row4.addView(restockBtn)
        row4.addView(setupBtn)
        row4.addView(autoBtn)

        bar.addView(row3)
        bar.addView(row4)

        val p = params(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, 100, 120)
        makeDraggable(grip, bar, p)
        wm.addView(bar, p)
        views.add(bar)
    }
}

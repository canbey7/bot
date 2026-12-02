package com.bot.app

import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.random.Random

class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private val views = ArrayList<View>()
    private val lockable = ArrayList<Pair<View, WindowManager.LayoutParams>>()
    private lateinit var lockBtn: TextView
    private lateinit var startBtn: TextView
    private lateinit var m1: View
    private lateinit var m2: View

    private var locked = false
    private var running = false
    private var step = 0
    private val handler = Handler(Looper.getMainLooper())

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
        addScanBox()
        m1 = addMarker("1", Color.parseColor("#EEEDFE"), Color.parseColor("#534AB7"), 200, 900)
        m2 = addMarker("2", Color.parseColor("#FAECE7"), Color.parseColor("#993C1D"), 500, 900)
        addBar()
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        for (v in views) {
            try { wm.removeView(v) } catch (e: Exception) { }
        }
        views.clear()
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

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
        if (!locked) setLocked(true)
        running = true
        step = 0
        startBtn.text = "Durdur"
        handler.post(loop)
    }

    private fun stopBot() {
        running = false
        handler.removeCallbacksAndMessages(null)
        startBtn.text = "Başlat"
    }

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
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    sx = e.rawX; sy = e.rawY; ox = p.x; oy = p.y
                }
                MotionEvent.ACTION_MOVE -> {
                    p.x = ox + (e.rawX - sx).toInt()
                    p.y = oy + (e.rawY - sy).toInt()
                    wm.updateViewLayout(target, p)
                }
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

    private fun addScanBox() {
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
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    sx = e.rawX; sy = e.rawY; ow = p.width; oh = p.height
                }
                MotionEvent.ACTION_MOVE -> {
                    p.width = maxOf(dp(40), ow + (e.rawX - sx).toInt())
                    p.height = maxOf(dp(40), oh + (e.rawY - sy).toInt())
                    wm.updateViewLayout(box, p)
                }
            }
            true
        }

        makeDraggable(box, box, p)
        wm.addView(box, p)
        views.add(box)
        lockable.add(Pair(box, p))
    }

    private fun setLocked(on: Boolean) {
        locked = on
        for ((v, p) in lockable) {
            p.flags = if (on) {
                p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            wm.updateViewLayout(v, p)
        }
        lockBtn.text = if (on) "Kilidi aç" else "Kilitle"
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
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setBackgroundColor(Color.parseColor("#F1EFE8"))
        bar.setPadding(dp(6), dp(4), dp(6), dp(4))

        val grip = barButton("≡")
        lockBtn = barButton("Kilitle")
        startBtn = barButton("Başlat")
        val close = barButton("Kapat")

        lockBtn.setOnClickListener {
            if (running) stopBot()
            setLocked(!locked)
        }
        startBtn.setOnClickListener {
            if (running) stopBot() else startBot()
        }
        close.setOnClickListener { stopSelf() }

        bar.addView(grip)
        bar.addView(lockBtn)
        bar.addView(startBtn)
        bar.addView(close)

        val p = params(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, 100, 120)
        makeDraggable(grip, bar, p)
        wm.addView(bar, p)
        views.add(bar)
    }
}

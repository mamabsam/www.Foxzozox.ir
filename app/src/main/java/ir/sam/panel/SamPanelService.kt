// ═══════════════════════════════════════════════════════════════════════════
//  SAM — Overlay Panel Engine  (v2.2  SHAPE-GATED HEAD LOCK)
//  مدیریت و طراحی: محمد سام
// ═══════════════════════════════════════════════════════════════════════════
//  رفتار: نشانه قرمز می‌شود → صعود پله‌ای تا سر → قفل و نگه‌داشت روی سر.
//  حسگر = خودِ نشانه. قرمز ماندن = هنوز روی بدن. قرمز رفتن = رسیدن به سر.
//  دروازه‌ی شکل، قرمزهای غیردشمن (ماشین، لامپ، دیوار) را رد می‌کند.
// ═══════════════════════════════════════════════════════════════════════════

package ir.sam.panel

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max

class SamPanelService : Service() {

    private lateinit var wm: WindowManager

    private var bubble: View? = null
    private var panel: View? = null
    private var status: TextView? = null
    private var banner: TextView? = null

    private var hs = false
    private var c2h = false
    private var profile = 1

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vd: VirtualDisplay? = null

    private var thread: HandlerThread? = null
    private var worker: Handler? = null
    private val ui = Handler(Looper.getMainLooper())

    private var lastFire = 0L
    private var redPrev = false
    private var redNow = false
    private var streak = 0

    private var lockState = 0
    private var climbed = 0f
    private var lockStart = 0L
    private var lastPulse = 0L

    private var calibStage = 0
    private var calibStrip: IntArray? = null
    private var calibRows = 0
    private var calibCol = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        thread = HandlerThread("sam-cap", Process.THREAD_PRIORITY_URGENT_DISPLAY)
        thread!!.start()
        worker = Handler(thread!!.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NID, buildNotification())
        profile = prefs().getInt(K_PROF, 1)

        val code = intent?.getIntExtra("code", 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra("data", Intent::class.java)
        else
            @Suppress("DEPRECATION") intent?.getParcelableExtra("data")

        if (reader == null && code != 0 && data != null) startCapture(code, data)
        if (bubble == null) addBubble()

        return START_STICKY
    }

    // ================= ضبط صفحه =================

    private fun startCapture(code: Int, data: Intent) {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = try { mgr.getMediaProjection(code, data) } catch (_: Throwable) { null } ?: return
        projection = p

        val dm = resources.displayMetrics
        val w = max(96, dm.widthPixels / SCALE)
        val h = max(96, dm.heightPixels / SCALE)

        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        reader = r

        vd = p.createVirtualDisplay(
            "sam-cap", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, worker
        )

        r.setOnImageAvailableListener({ ir ->
            val img = try { ir.acquireLatestImage() } catch (_: Throwable) { null }
            if (img != null) {
                try { onFrame(img) } catch (_: Throwable) {} finally { img.close() }
            }
        }, worker)

        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { releaseCapture() }
        }, worker)
    }

    private class Frame(val buf: ByteBuffer, val w: Int, val h: Int, val stride: Int) {
        fun red(x: Int, y: Int): Boolean {
            val i = y * stride + x * 4
            if (i < 0 || i + 3 >= buf.limit()) return false
            val r = buf.get(i).toInt() and 0xFF
            val g = buf.get(i + 1).toInt() and 0xFF
            val b = buf.get(i + 2).toInt() and 0xFF
            return r > 138 && r > g * 1.48f && r > b * 1.48f
        }

        fun lum(x: Int, y: Int): Int {
            val i = y * stride + x * 4
            if (i < 0 || i + 3 >= buf.limit()) return 0
            val r = buf.get(i).toInt() and 0xFF
            val g = buf.get(i + 1).toInt() and 0xFF
            val b = buf.get(i + 2).toInt() and 0xFF
            return (r * 77 + g * 151 + b * 28) shr 8
        }
    }

    private class Probe {
        var total = 0
        var minX = Int.MAX_VALUE
        var maxX = -1
        var minY = Int.MAX_VALUE
        var maxY = -1
        val bw: Int get() = if (maxX < minX) 0 else maxX - minX + 1
        val bh: Int get() = if (maxY < minY) 0 else maxY - minY + 1
    }

    private fun onFrame(img: Image) {
        val ts = img.timestamp / 1_000_000L
        val now = System.currentTimeMillis()
        if (now - ts > 220) return

        val plane = img.planes[0]
        val f = Frame(plane.buffer, img.width, img.height, plane.rowStride)

        if (calibStage == 1) { grabRef(f); return }
        if (calibStage == 2) { finishCalib(f); return }

        if (!hs && !c2h) { lockState = 0; return }
        if (!AimAssistService.ready) return

        val shapeOk = isCrosshair(probe(f))
        val wasRed = redPrev
        redNow = shapeOk
        redPrev = shapeOk
        if (shapeOk) streak++ else streak = 0

        if (now - lastFire < COOLDOWN) return

        if (lockState == 0 && !wasRed && shapeOk && streak >= 2) { startSeek(now); return }
        if (lockState == 2 && !shapeOk && now - lastPulse > RELEASE_MS) { lockState = 0; return }

        if (lockState == 2) {
            if (now - lockStart > HOLD_MAX) { lockState = 0; return }
            if (shapeOk && now - lastPulse > PULSE_MS) pulse(now)
        }
    }

    private fun probe(f: Frame): Probe {
        val out = Probe()
        val cx = f.w / 2
        val cy = (f.h * 0.50f).toInt()
        val rx = max(4, (f.w * 0.10f).toInt())
        val ry = max(4, (f.h * 0.09f).toInt())
        var y = cy - ry
        while (y <= cy + ry) {
            var x = cx - rx
            while (x <= cx + rx) {
                if (f.red(x, y)) {
                    out.total++
                    if (x < out.minX) out.minX = x
                    if (x > out.maxX) out.maxX = x
                    if (y < out.minY) out.minY = y
                    if (y > out.maxY) out.maxY = y
                }
                x++
            }
            y++
        }
        return out
    }

    private fun isCrosshair(p: Probe): Boolean {
        if (p.total < HIT_MIN || p.total > MAX_RED) return false
        if (p.bw < 4 || p.bh < 4) return false
        if (p.bw > 28 || p.bh > 28) return false
        val ratio = p.bw.toFloat() / p.bh.toFloat()
        return ratio in 0.55f..1.8f
    }

    // ================= قفل =================

    private fun offsetPx(): Float {
        val pxDp = prefs().getFloat(K_PXDP, resources.displayMetrics.density)
        val baseDp = when (profile) { 0 -> 18f; 2 -> 7f; else -> 12f }
        return (baseDp * pxDp).coerceIn(6f, 120f)
    }

    private fun aimPoint(): Pair<Float, Float> {
        val dm = resources.displayMetrics
        return Pair(dm.widthPixels * 0.80f, dm.heightPixels * 0.56f)
    }

    private fun startSeek(now: Long) {
        val off = offsetPx()

        if (!hs) {
            val (ax, ay) = aimPoint()
            AimAssistService.swipe(ax, ay, 0f, -off * 0.7f, 55)
            lastFire = now
            ui.post { status?.text = "C2H ●" }
            return
        }

        lockState = 1
        climbed = 0f
        lockStart = now

        val learned = prefs().getFloat(K_LEARN, 0f)
        if (learned > 3f) {
            val jump = (learned * 0.7f).coerceAtMost(off * 1.4f)
            val (ax, ay) = aimPoint()
            AimAssistService.swipe(ax, ay, 0f, -jump, 46)
            climbed = jump
            lastFire = now
            worker?.postDelayed({
                if (lockState != 1) return@postDelayed
                if (!redNow) settle(jump * 0.25f)
                else stepOnce((off * 0.16f).coerceAtLeast(2f), off * 1.7f, 0)
            }, SEEK_MS)
        } else {
            stepOnce((off * 0.24f).coerceAtLeast(3f), off * 1.7f, 0)
        }
        ui.post { status?.text = "HS ● صعود" }
    }

    private fun stepOnce(step: Float, cap: Float, n: Int) {
        if (lockState != 1) return
        val (ax, ay) = aimPoint()
        AimAssistService.swipe(ax, ay, 0f, -step, 32)
        climbed += step
        lastFire = System.currentTimeMillis()

        worker?.postDelayed({
            if (lockState != 1) return@postDelayed
            if (!redNow) { settle(step * 0.9f); return@postDelayed }
            if (climbed >= cap || n >= 9) {
                lockState = 2
                lockStart = System.currentTimeMillis()
                lastPulse = System.currentTimeMillis()
                remember(climbed)
                ui.post { status?.text = "HS ● قفل" }
                return@postDelayed
            }
            stepOnce(step, cap, n + 1)
        }, SEEK_MS)
    }

    private fun settle(back: Float) {
        val (ax, ay) = aimPoint()
        AimAssistService.swipe(ax, ay, 0f, back, 38)
        lockState = 2
        lockStart = System.currentTimeMillis()
        lastPulse = System.currentTimeMillis()
        remember(climbed - back)
        ui.post { status?.text = "HS ● قفل" }
    }

    private fun remember(px: Float) {
        if (px < 3f || px > 200f) return
        val old = prefs().getFloat(K_LEARN, 0f)
        val merged = if (old <= 0f) px else old * 0.6f + px * 0.4f
        prefs().edit().putFloat(K_LEARN, merged).apply()
    }

    private fun pulse(now: Long) {
        val off = offsetPx()
        val (ax, ay) = aimPoint()
        AimAssistService.swipe(ax, ay, 0f, -off * 0.10f, 30)
        lastPulse = now
        lastFire = now
    }

    // ================= کالیبراسیون =================

    fun calibrate() {
        if (reader == null) { toast("اول کپچر لازم است"); return }
        calibStage = 1
        status?.text = "کالیبراسیون… آماده"
        ui.postDelayed({
            if (calibStage != 1) return@postDelayed
            val dm = resources.displayMetrics
            AimAssistService.swipe(dm.widthPixels * 0.80f, dm.heightPixels * 0.56f, 0f, -dp(24f), 130)
            calibStage = 2
            status?.text = "کالیبراسیون… اندازه‌گیری"
            ui.postDelayed({
                if (calibStage == 2) { calibStage = 0; status?.text = "کالیبراسیون ناموفق (صحنه ساکن نبود)" }
            }, 1400)
        }, 120)
    }

    private fun grabRef(f: Frame) {
        val col = (f.w * 0.86f).toInt().coerceIn(0, f.w - 1)
        val y0 = (f.h * 0.32f).toInt()
        val y1 = (f.h * 0.68f).toInt()
        val rows = y1 - y0
        if (rows < 12) return
        val a = IntArray(rows)
        for (i in 0 until rows) a[i] = f.lum(col, y0 + i)
        calibStrip = a
        calibRows = rows
        calibCol = col
        calibStage = 0
        status?.text = "کالیبراسیون… مرجع گرفته شد"
        ui.postDelayed({ if (calibStrip != null && calibStage == 0) calibStage = 2 }, 210)
    }

    private fun finishCalib(f: Frame) {
        val a = calibStrip ?: return
        val col = calibCol.coerceIn(0, f.w - 1)
        val y0 = (f.h * 0.32f).toInt()
        val rows = calibRows
        var bestDy = 0
        var bestSad = Int.MAX_VALUE

        for (dy in -16..16) {
            var sad = 0
            var n = 0
            var i = 4
            while (i < rows - 4) {
                val yb = y0 + i + dy
                if (yb in 0 until f.h) {
                    sad += abs(a[i] - f.lum(col, yb))
                    n++
                }
                i += 2
            }
            if (n > rows / 3 && sad / n < bestSad) { bestSad = sad / n; bestDy = dy }
        }

        calibStage = 0
        calibStrip = null

        if (abs(bestDy) < 2 || bestSad > 42) {
            status?.text = "کالیبراسیون: صحنه ساکن بود، پیش‌فرض ماند"
            return
        }

        val pxPerDp = (abs(bestDy).toFloat() * SCALE) / 24f
        if (pxPerDp < 0.4f || pxPerDp > 14f) {
            status?.text = "کالیبراسیون: مقدار غیرمنطقی، رد شد"
            return
        }
        prefs().edit().putFloat(K_PXDP, pxPerDp).apply()
        status?.text = "کالیبراسیون ✓ ${"%.2f".format(pxPerDp)} px/dp"
    }

    // ================= حباب =================

    private fun addBubble() {
        val size = dp(50f)
        val v = TextView(this).apply {
            text = "S"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            elevation = dp(8f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                gradientType = GradientDrawable.LINEAR_GRADIENT
                colors = intArrayOf(Color.parseColor("#FF3B6B"), Color.parseColor("#8B00FF"))
                setStroke(dp(2f), Color.parseColor("#88FFFFFF"))
            }
        }

        val lp = overlayParams(size, size).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8f)
            y = dp(150f)
        }

        var bx = 0
        var by = 0
        var tx = 0f
        var ty = 0f

        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    bx = lp.x; by = lp.y; tx = e.rawX; ty = e.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = bx + (e.rawX - tx).toInt()
                    lp.y = by + (e.rawY - ty).toInt()
                    try { wm.updateViewLayout(v, lp) } catch (_: Throwable) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (abs(e.rawX - tx) < dp(9f) && abs(e.rawY - ty) < dp(9f)) togglePanel()
                    true
                }
                else -> false
            }
        }

        bubble = v
        try { wm.addView(v, lp) } catch (_: Throwable) {}
    }

    // ================= پنل =================

    private fun togglePanel() {
        if (panel != null) { removePanel(); return }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(14f))
            elevation = dp(12f)
            background = GradientDrawable().apply {
                cornerRadius = dp(18f)
                setColor(Color.parseColor("#F20B0F14"))
                setStroke(dp(1f), Color.parseColor("#33FFFFFF"))
            }
        }

        card.addView(header())
        card.addView(divider())
        card.addView(rowSwitch("قفل سر — HS", "صعود تا سر و نگه‌داشت") { hs = it })
        card.addView(rowSwitch("چست ← هد — C2H", "ضربه‌ی ملایم وست به سر") { c2h = it })
        card.addView(divider())
        card.addView(profileRow())
        card.addView(actionBtn("کالیبراسیون دقت", "#3A6BFF") { calibrate() })
        card.addView(actionBtn("پرواز — FLY", "#7A00FF") { fly() })
        card.addView(actionBtn("بوست / کاهش لگ", "#0E7C66") { boost() })

        val st = TextView(this).apply {
            text = if (reader != null) "آماده" else "کپچر آماده نیست"
            setTextColor(Color.parseColor("#8A94A6"))
            textSize = 9f
            setPadding(0, dp(8f), 0, 0)
        }
        status = st
        card.addView(st)

        val lp = overlayParams(dp(238f), WindowManager.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8f)
            y = dp(210f)
        }

        panel = card
        try { wm.addView(card, lp) } catch (_: Throwable) {}
    }

    private fun profileRow(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(6f), 0, dp(2f))

        addView(TextView(this@SamPanelService).apply {
            text = "برد"
            setTextColor(Color.parseColor("#8A94A6"))
            textSize = 10f
            width = dp(30f)
        })

        val names = arrayOf("نزدیک", "متوسط", "دور")
        for (i in 0..2) {
            addView(TextView(this@SamPanelService).apply {
                text = names[i]
                textSize = 10f
                gravity = Gravity.CENTER
                setPadding(dp(8f), dp(5f), dp(8f), dp(5f))
                tag = i
                background = GradientDrawable().apply {
                    cornerRadius = dp(9f)
                    setColor(Color.parseColor(if (i == profile) "#3A6BFF" else "#1A2330"))
                }
                setOnClickListener {
                    profile = i
                    prefs().edit().putInt(K_PROF, i).apply()
                    refreshProfile()
                }
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(5f) })
        }
    }

    private fun refreshProfile() {
        val row = panel as? LinearLayout ?: return
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i) as? LinearLayout ?: continue
            for (j in 0 until child.childCount) {
                val t = child.getChildAt(j) as? TextView ?: continue
                val idx = t.tag as? Int ?: continue
                (t.background as? GradientDrawable)?.setColor(
                    Color.parseColor(if (idx == profile) "#3A6BFF" else "#1A2330")
                )
            }
        }
    }

    private fun header(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL

        addView(TextView(this@SamPanelService).apply {
            text = "SAM"
            setTextColor(Color.WHITE)
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.2f
        })
        addView(TextView(this@SamPanelService).apply {
            text = "  مدیریت: محمد سام"
            setTextColor(Color.parseColor("#8A94A6"))
            textSize = 9f
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(TextView(this@SamPanelService).apply {
            text = "✕"
            setTextColor(Color.parseColor("#FF3B6B"))
            textSize = 15f
            gravity = Gravity.CENTER
            setOnClickListener { togglePanel() }
        }, LinearLayout.LayoutParams(dp(26f), dp(26f)))
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(Color.parseColor("#1E2A36"))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(1f)
        ).apply { topMargin = dp(7f); bottomMargin = dp(3f) }
    }

    private fun rowSwitch(title: String, sub: String, on: (Boolean) -> Unit): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6f), 0, dp(6f))

            addView(LinearLayout(this@SamPanelService).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@SamPanelService).apply {
                    text = title
                    setTextColor(Color.WHITE)
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                })
                addView(TextView(this@SamPanelService).apply {
                    text = sub
                    setTextColor(Color.parseColor("#7A8496"))
                    textSize = 9f
                })
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            addView(Switch(this@SamPanelService).apply {
                setOnCheckedChangeListener { _, b -> on(b) }
            })
        }

    private fun actionBtn(title: String, hex: String, on: () -> Unit): View =
        Button(this).apply {
            text = title
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            stateListAnimator = null
            background = GradientDrawable().apply {
                cornerRadius = dp(11f)
                setColor(Color.parseColor(hex))
            }
            setOnClickListener { on() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(37f)
            ).apply { topMargin = dp(7f) }
        }

    private fun removePanel() {
        val p = panel ?: return
        panel = null
        status = null
        try { wm.removeView(p) } catch (_: Throwable) {}
    }

    // ================= پرواز =================

    private fun fly() {
        if (!AimAssistService.ready) { toast("دسترس‌پذیری SAM خاموش است"); return }

        showBanner("اتصال قطع شد…")
        val dm = resources.displayMetrics
        val x = dm.widthPixels * 0.80f
        val y = dm.heightPixels * 0.60f

        var d = 0L
        repeat(5) {
            ui.postDelayed({ AimAssistService.swipe(x, y, 0f, -dp(26f), 70) }, d)
            d += 85
        }
        ui.postDelayed({ showBanner("اتصال برقرار شد ✓") }, 1150)
        ui.postDelayed({ hideBanner() }, 2700)
    }

    private fun showBanner(t: String) {
        val b = banner
        if (b != null) { b.text = t; return }

        val v = TextView(this).apply {
            text = t
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(dp(16f), dp(7f), dp(16f), dp(7f))
            background = GradientDrawable().apply {
                cornerRadius = dp(20f)
                setColor(Color.parseColor("#D9111111"))
            }
        }
        val lp = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(28f)
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        banner = v
        try { wm.addView(v, lp) } catch (_: Throwable) {}
    }

    private fun hideBanner() {
        val b = banner ?: return
        banner = null
        try { wm.removeView(b) } catch (_: Throwable) {}
    }

    // ================= بوست =================

    private fun boost() {
        var freed = 0
        try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            for (p in packageManager.getInstalledPackages(0)) {
                am.killBackgroundProcesses(p.packageName)
                freed++
            }
        } catch (_: Throwable) {}
        try { cacheDir.deleteRecursively() } catch (_: Throwable) {}

        val animOk = try {
            Settings.Global.putFloat(contentResolver, Settings.Global.WINDOW_ANIMATION_SCALE, 0f)
            Settings.Global.putFloat(contentResolver, Settings.Global.TRANSITION_ANIMATION_SCALE, 0f)
            Settings.Global.putFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
            true
        } catch (_: Throwable) { false }

        status?.text = if (animOk) "بوست اعمال شد ✓"
        else "RAM آزاد شد ($freed) — انیمیشن: adb لازم"
    }

    // ================= کمکی =================

    private fun overlayParams(w: Int, h: Int) = WindowManager.LayoutParams(
        w, h,
        if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT
    )

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL, "SAM", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            ch.enableVibration(false)
            ch.setSound(null, null)
            nm.createNotificationChannel(ch)
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("SAM")
            .setContentText("پنل فعال است")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    private fun releaseCapture() {
        try { vd?.release() } catch (_: Throwable) {}
        try { reader?.close() } catch (_: Throwable) {}
        vd = null
        reader = null
        val p = projection
        projection = null
        try { p?.stop() } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        removePanel()
        hideBanner()
        bubble?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
        bubble = null
        releaseCapture()
        thread?.quitSafely()
        super.onDestroy()
    }

    private fun prefs() = getSharedPreferences(PREF, MODE_PRIVATE)
    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    companion object {
        const val ENGINE = "SAM v2.2 SHAPE-GATED"

        private const val NID = 1102
        private const val CHANNEL = "sam_panel"
        private const val PREF = "sam_cfg"
        private const val K_PXDP = "pxdp"
        private const val K_PROF = "prof"
        private const val K_LEARN = "learn"
        private const val SCALE = 4
        private const val HIT_MIN = 6
        private const val MAX_RED = 220
        private const val COOLDOWN = 105L
        private const val SEEK_MS = 85L
        private const val PULSE_MS = 135L
        private const val RELEASE_MS = 400L
        private const val HOLD_MAX = 1600L
    }
}

/** موتور تزریق لمس — تنها راه ژست بدون روت */
class AimAssistService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
        val info = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_DEFAULT
            notificationTimeout = 100
        }
        info.setCapabilities(AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES)
        try { setServiceInfo(info) } catch (_: Throwable) {}
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: AimAssistService? = null
            private set

        val ready: Boolean get() = instance != null

        fun swipe(x: Float, y: Float, dx: Float, dy: Float, ms: Long): Boolean {
            val s = instance ?: return false
            val dm = s.resources.displayMetrics
            val sx = x.coerceIn(8f, dm.widthPixels - 8f)
            val sy = y.coerceIn(8f, dm.heightPixels - 8f)
            val ex = (x + dx).coerceIn(8f, dm.widthPixels - 8f)
            val ey = (y + dy).coerceIn(8f, dm.heightPixels - 8f)

            val path = Path().apply {
                moveTo(sx, sy)
                lineTo(ex, ey)
            }
            val g = GestureDescription.Builder()
                .addStroke(
                    GestureDescription.StrokeDescription(path, 0L, ms.coerceIn(30L, 140L))
                )
                .build()
            return try { s.dispatchGesture(g, null, null) } catch (_: Throwable) { false }
        }
    }
}

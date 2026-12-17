package ir.sam.panel

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private val ui = Handler(Looper.getMainLooper())

    private val proj = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK && r.data != null) {
            startPanel(r.resultCode, r.data)
        } else {
            toast("بدون ضبط صفحه، قفل سر فعال نمی‌شود")
            startPanel(0, null)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0F14"))
            setPadding(dp(24), dp(54), dp(24), dp(24))
        }

        root.addView(TextView(this).apply {
            text = "SAM"
            setTextColor(Color.WHITE)
            textSize = 46f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.28f
        })
        root.addView(TextView(this).apply {
            text = "مدیریت: محمد سام"
            setTextColor(Color.parseColor("#FF3B6B"))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = "نسخه ۲.۲  •  قفل سر روی نشانه‌ی قرمز"
            setTextColor(Color.parseColor("#8A94A6"))
            textSize = 11f
            setPadding(0, dp(8), 0, dp(18))
        })

        root.addView(card("۱", "اجازه‌ی نمایش روی صفحه", "بدون این، پنل بالا نمی‌آید") { overlayPerm() })
        root.addView(card("۲", "دسترس‌پذیری SAM", "موتور تزریق لمس") { accPerm() })
        root.addView(card("۳", "روشن کردن پنل", "پنل + ورود خودکار به بازی") { begin() })

        root.addView(TextView(this).apply {
            text = "ترتیب: ۱ ← ۲ ← ۳. بعد از روشن شدن، دکمه‌ی گرد S ظاهر می‌شود. " +
                "دکمه را بکش هر جا خواستی. تیک «قفل سر» را بزن، پروفایل برد را انتخاب کن، " +
                "و یک بار در لابی «کالیبراسیون دقت» را اجرا کن. " +
                "۱۵ تا ۲۰ قفل اول را بزن تا آفست سر تو یاد گرفته شود."
            setTextColor(Color.parseColor("#6C7686"))
            textSize = 10f
            setPadding(0, dp(22), 0, 0)
        })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun card(num: String, title: String, sub: String, on: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(14f)
                setColor(Color.parseColor("#141A22"))
                setStroke(dp(1), Color.parseColor("#22303D"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }

            addView(TextView(this@MainActivity).apply {
                text = num
                setTextColor(Color.parseColor("#FF3B6B"))
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                width = dp(30)
            })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@MainActivity).apply {
                    text = title
                    setTextColor(Color.WHITE)
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                })
                addView(TextView(this@MainActivity).apply {
                    text = sub
                    setTextColor(Color.parseColor("#8A94A6"))
                    textSize = 10f
                })
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            setOnClickListener { on() }
        }

    private fun begin() {
        if (!Settings.canDrawOverlays(this)) { overlayPerm(); return }
        if (AimAssistService.instance == null) {
            toast("اول دسترس‌پذیری SAM را روشن کن")
            accPerm()
            return
        }
        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        proj.launch(mgr.createScreenCaptureIntent())
    }

    private fun startPanel(code: Int, data: Intent?) {
        val i = Intent(this, SamPanelService::class.java)
        if (code != 0 && data != null) {
            i.putExtra("code", code)
            i.putExtra("data", data)
        }
        ContextCompat.startForegroundService(this, i)
        toast("SAM روشن شد")
        ui.postDelayed({ launchGame() }, 900)
        ui.postDelayed({ finish() }, 1300)
    }

    private fun launchGame() {
        for (p in arrayOf("com.dts.freefireth", "com.dts.freefiremax")) {
            val i = packageManager.getLaunchIntentForPackage(p)
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
                return
            }
        }
        toast("فری فایر پیدا نشد")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.dts.freefireth")))
        } catch (_: Throwable) {}
    }

    private fun overlayPerm() {
        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    }

    private fun accPerm() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        toast("SAM را در لیست پیدا و روشن کن")
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()
}

package ir.screenmirror

import android.app.Activity
import android.content.*
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.*

class MainActivity : Activity() {
    private val blue = Color.parseColor("#2196F3")
    private val dark = Color.parseColor("#080D18")
    private lateinit var root: LinearLayout
    private var requestDialog: android.app.AlertDialog? = null
    private val requestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != CaptureService.ACTION_REQUEST) return
            runOnUiThread { showIncomingRequest() }
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val needed = mutableListOf("android.permission.RECORD_AUDIO")
        if (Build.VERSION.SDK_INT >= 33) needed.add("android.permission.POST_NOTIFICATIONS")
        requestPermissions(needed.toTypedArray(), 1)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setBackgroundColor(dark); setPadding(36, 36, 36, 36)
        }
        setContentView(root)
        home()
    }

    override fun onResume() {
        super.onResume()
        val f = IntentFilter(CaptureService.ACTION_REQUEST)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(requestReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(requestReceiver, f)
    }
    override fun onPause() {
        try { unregisterReceiver(requestReceiver) } catch (_: Exception) {}
        super.onPause()
    }

    private fun tv(t: String, sp: Float, c: Int = Color.WHITE): TextView =
        TextView(this).apply { text=t; textSize=sp; setTextColor(c); gravity=Gravity.CENTER; setPadding(8,14,8,14) }
    private fun btn(t: String, f: () -> Unit): Button = Button(this).apply {
        text=t; setTextColor(Color.WHITE); backgroundTintList=android.content.res.ColorStateList.valueOf(blue)
        layoutParams=LinearLayout.LayoutParams(-1,-2).apply { setMargins(0,12,0,12) }
        setOnClickListener { f() }
    }

    private fun home() {
        root.removeAllViews()
        root.addView(tv("RAD MIRROR", 30f, blue).apply { typeface=Typeface.DEFAULT_BOLD; letterSpacing=.12f })
        root.addView(tv("انتقال بی‌سیم تصویر و صدا", 16f, Color.LTGRAY))
        root.addView(tv("بدون رمز • با تأیید دو طرف • بدون اینترنت", 13f, Color.GRAY))
        root.addView(btn("📡 اشتراک‌گذاری صفحه این دستگاه") { startShare() })
        root.addView(btn("👁 درخواست مشاهده دستگاه دیگر") {
            startActivity(Intent(this, ViewerActivity::class.java))
        })
        root.addView(btn("تنظیمات Wi-Fi") { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) })
        root.addView(tv("هر دو دستگاه باید به یک شبکه Wi-Fi متصل باشند.", 12f, Color.GRAY))
    }

    private fun startShare() {
        val mm=getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mm.createScreenCaptureIntent(),100)
    }
    override fun onActivityResult(rc:Int,res:Int,data:Intent?) {
        super.onActivityResult(rc,res,data)
        if(rc!=100 || res!=RESULT_OK || data==null) return
        val m=android.util.DisplayMetrics()
        @Suppress("DEPRECATION") windowManager.defaultDisplay.getRealMetrics(m)
        val i=Intent(this,CaptureService::class.java)
            .putExtra("code",res).putExtra("data",data)
            .putExtra("w",m.widthPixels).putExtra("h",m.heightPixels).putExtra("dpi",m.densityDpi)
        if(Build.VERSION.SDK_INT>=26) startForegroundService(i) else startService(i)
        sharingUi()
    }
    private fun sharingUi() {
        root.removeAllViews()
        root.addView(tv("اشتراک‌گذاری فعال است",24f,blue))
        val status=tv("منتظر درخواست اتصال…",16f,Color.LTGRAY); root.addView(status)
        root.addView(btn("توقف اشتراک‌گذاری") { stopService(Intent(this,CaptureService::class.java)); home() })
        val h=android.os.Handler(mainLooper)
        val r=object:Runnable { override fun run() {
            if(!CaptureService.active) { home(); return }
            status.text=if(CaptureService.connected) "🟢 دستگاه متصل است" else "منتظر درخواست اتصال…"
            h.postDelayed(this,700)
        } }
        h.post(r)
    }
    private fun showIncomingRequest() {
        if(isFinishing || requestDialog?.isShowing==true) return
        requestDialog=android.app.AlertDialog.Builder(this)
            .setTitle("درخواست اتصال")
            .setMessage("دستگاه دیگری درخواست مشاهده صفحه و صدای این گوشی را دارد. اجازه می‌دهید؟")
            .setPositiveButton("قبول") { _,_ -> CaptureService.decide(true) }
            .setNegativeButton("رد درخواست") { _,_ -> CaptureService.decide(false) }
            .setOnCancelListener { CaptureService.decide(false) }
            .create().also { it.show() }
    }
}

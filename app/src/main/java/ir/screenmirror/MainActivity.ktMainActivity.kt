package ir.screenmirror

import android.app.Activity
import android.content.*
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.projection.MediaProjectionManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.*

/** وضعیت اتصال Wi-Fi Direct؛ ViewerActivity از آن برای پیدا کردن گوشی مقابل استفاده می‌کند. */
object P2pState {
    @Volatile var connected = false
    @Volatile var isOwner = false
    @Volatile var ownerIp: String? = null
}

class MainActivity : Activity() {
    private val blue = Color.parseColor("#2196F3")
    private val deepBlue = Color.parseColor("#1565C0")
    private val cyan = Color.parseColor("#00B0FF")
    private val red = Color.parseColor("#C62828")
    private val dark = Color.parseColor("#080D18")
    private val card = Color.parseColor("#111C33")

    private lateinit var root: LinearLayout
    private var requestDialog: android.app.AlertDialog? = null
    private var screen = 0 // 0 خانه، 1 اشتراک‌گذاری، 2 Wi-Fi Direct

    private var reqRegistered = false
    private var p2pRegistered = false
    private var p2p: WifiP2pManager? = null
    private var chan: WifiP2pManager.Channel? = null
    private var p2pOn = true
    private var peers: List<WifiP2pDevice> = emptyList()
    private var directStatus: TextView? = null
    private var peerBox: LinearLayout? = null
    private var linkText: TextView? = null

    private val noop = object : WifiP2pManager.ActionListener {
        override fun onSuccess() {}
        override fun onFailure(reason: Int) {}
    }

    private val requestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != CaptureService.ACTION_REQUEST) return
            runOnUiThread { showIncomingRequest() }
        }
    }

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, i: Intent?) {
            if (i == null) return
            try {
                when (i.action) {
                    WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                        p2pOn = i.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                        if (screen == 2 && !p2pOn) setStatus("Wi-Fi گوشی خاموش است. آن را روشن کنید.")
                    }
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> if (screen == 2) loadPeers()
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> refreshConnection()
                }
            } catch (_: Throwable) {}
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)

        // گزارش خطا: اگر برنامه بسته شود، دفعه بعد متن خطا را نشان می‌دهد
        val prefs = getSharedPreferences("crash", MODE_PRIVATE)
        Thread.setDefaultUncaughtExceptionHandler { _, e ->
            try { prefs.edit().putString("trace", android.util.Log.getStackTraceString(e).take(3500)).commit() } catch (_: Throwable) {}
            android.os.Process.killProcess(android.os.Process.myPid())
            System.exit(10)
        }
        val last = prefs.getString("trace", null)
        if (last != null) { showCrash(prefs, last); return }

        val needed = mutableListOf("android.permission.RECORD_AUDIO")
        if (Build.VERSION.SDK_INT >= 33) {
            needed.add("android.permission.POST_NOTIFICATIONS")
            needed.add("android.permission.NEARBY_WIFI_DEVICES")
        } else {
            needed.add("android.permission.ACCESS_FINE_LOCATION")
        }
        requestPermissions(needed.toTypedArray(), 1)

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(24), dp(20), dp(12))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root, FrameLayout.LayoutParams(-1, -2))
        }
        val footer = TextView(this).apply {
            text = "طراحی شده توسط استاد جلالی"
            textSize = 13f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(14))
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(dark)
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(footer, LinearLayout.LayoutParams(-1, -2))
        }
        setContentView(page)
        home()
        if (CaptureService.active) sharingUi()
    }

    private fun showCrash(prefs: SharedPreferences, trace: String) {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(dark)
            setPadding(dp(12), dp(24), dp(12), dp(12))
        }
        col.addView(tv("برنامه دفعه قبل با خطا بسته شد. از همین صفحه عکس بگیر و بفرست.", 15f, Color.parseColor("#FFB74D")))
        val t = TextView(this).apply {
            text = trace; textSize = 11f; setTextColor(Color.WHITE)
            setTextIsSelectable(true); setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val sv = ScrollView(this).apply { addView(t) }
        col.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f))
        col.addView(btn("ادامه", blue, h = 56, sp = 16f) {
            prefs.edit().remove("trace").commit()
            recreate()
        })
        setContentView(col)
    }

    override fun onResume() {
        super.onResume()
        try {
            val f = IntentFilter(CaptureService.ACTION_REQUEST)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(requestReceiver, f, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(requestReceiver, f)
            reqRegistered = true
        } catch (_: Throwable) {}
        if (screen == 2) registerP2p()
        if (p2p != null) refreshConnection()
    }

    override fun onPause() {
        if (reqRegistered) {
            try { unregisterReceiver(requestReceiver) } catch (_: Exception) {}
            reqRegistered = false
        }
        unregisterP2p()
        super.onPause()
    }

    // ---------- ابزارهای ساخت رابط ----------
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun tv(t: String, sp: Float, c: Int = Color.WHITE): TextView =
        TextView(this).apply {
            text = t; textSize = sp; setTextColor(c); gravity = Gravity.CENTER
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }

    private fun rounded(fill: Int, stroke: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setShape(GradientDrawable.RECTANGLE)
            cornerRadius = dp(18).toFloat()
            setColor(fill)
            if (stroke != 0) setStroke(dp(2), stroke)
        }

    private fun btn(t: String, fill: Int, h: Int = 84, sp: Float = 19f, stroke: Int = 0, f: () -> Unit): Button =
        Button(this).apply {
            text = t
            textSize = sp
            transformationMethod = null
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            background = RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), rounded(fill, stroke), null)
            stateListAnimator = null
            minHeight = dp(h)
            minimumHeight = dp(h)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(8), 0, dp(8)) }
            setPadding(dp(12), dp(14), dp(12), dp(14))
            setOnClickListener { f() }
        }

    private fun gap(h: Int): View = View(this).apply { layoutParams = LinearLayout.LayoutParams(-1, dp(h)) }

    // ---------- صفحه اصلی ----------
    private fun home() {
        screen = 0
        root.removeAllViews()
        root.addView(tv("RadScreen", 40f, blue).apply { typeface = Typeface.DEFAULT_BOLD; letterSpacing = .06f })
        root.addView(tv("انتقال بی‌سیم تصویر و صدا", 17f, Color.LTGRAY))
        val lt = tv("", 14f, Color.GRAY)
        linkText = lt
        root.addView(lt)
        updateLinkText()
        root.addView(gap(8))
        root.addView(btn("📡  اشتراک‌گذاری صفحه این دستگاه", blue) { startShare() })
        root.addView(btn("👁  مشاهده صفحه دستگاه دیگر", deepBlue) {
            startActivity(Intent(this, ViewerActivity::class.java))
        })
        root.addView(btn("📶  اتصال مستقیم دو گوشی (Wi-Fi Direct)", dark, stroke = cyan) { directScreen() })
        root.addView(btn("تنظیمات Wi-Fi", card, h = 56, sp = 15f) { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) })
        root.addView(tv("ابتدا دو گوشی را با Wi-Fi Direct وصل کنید؛ بدون هات‌اسپات و بدون اینترنت.", 12f, Color.GRAY))
    }

    private fun updateLinkText() {
        if (screen != 0) return
        val t = linkText ?: return
        if (P2pState.connected) {
            t.text = "🟢 Wi-Fi Direct متصل است"
            t.setTextColor(Color.parseColor("#4CAF50"))
        } else {
            t.text = "⚪ Wi-Fi Direct متصل نیست"
            t.setTextColor(Color.GRAY)
        }
    }

    // ---------- اشتراک‌گذاری ----------
    private fun startShare() {
        val mm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mm.createScreenCaptureIntent(), 100)
    }

    override fun onActivityResult(rc: Int, res: Int, data: Intent?) {
        super.onActivityResult(rc, res, data)
        if (rc != 100 || res != RESULT_OK || data == null) return
        val m = android.util.DisplayMetrics()
        @Suppress("DEPRECATION") windowManager.defaultDisplay.getRealMetrics(m)
        val i = Intent(this, CaptureService::class.java)
            .putExtra("code", res).putExtra("data", data)
            .putExtra("w", m.widthPixels).putExtra("h", m.heightPixels).putExtra("dpi", m.densityDpi)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        sharingUi()
    }

    private fun sharingUi() {
        screen = 1
        root.removeAllViews()
        root.addView(tv("اشتراک‌گذاری فعال است", 26f, blue).apply { typeface = Typeface.DEFAULT_BOLD })
        val status = tv("منتظر درخواست اتصال…", 17f, Color.LTGRAY)
        root.addView(status)
        root.addView(gap(8))
        root.addView(btn("⛔  توقف اشتراک‌گذاری", red) {
            stopService(Intent(this, CaptureService::class.java)); home()
        })
        val h = android.os.Handler(mainLooper)
        val t0 = System.currentTimeMillis()
        val r = object : Runnable {
            override fun run() {
                if (screen != 1) return
                // چند ثانیه اول صبر می‌کنیم تا سرویس کاملاً شروع شود
                if (!CaptureService.active && System.currentTimeMillis() - t0 > 4000) { home(); return }
                status.text = if (CaptureService.connected) "🟢 دستگاه متصل است" else "منتظر درخواست اتصال…"
                h.postDelayed(this, 700)
            }
        }
        h.post(r)
    }

    private fun showIncomingRequest() {
        if (isFinishing || requestDialog?.isShowing == true) return
        requestDialog = android.app.AlertDialog.Builder(this)
            .setTitle("درخواست اتصال")
            .setMessage("دستگاه دیگری درخواست مشاهده صفحه و صدای این گوشی را دارد. اجازه می‌دهید؟")
            .setPositiveButton("قبول") { _, _ -> CaptureService.decide(true) }
            .setNegativeButton("رد درخواست") { _, _ -> CaptureService.decide(false) }
            .setOnCancelListener { CaptureService.decide(false) }
            .create().also { it.show() }
    }

    // ---------- Wi-Fi Direct (فقط وقتی صفحه‌اش باز شود فعال می‌شود) ----------
    private fun initP2p() {
        if (p2p != null) return
        try {
            val m = getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
            if (m != null) {
                chan = m.initialize(this, mainLooper, null)
                p2p = m
            }
        } catch (_: Throwable) {}
    }

    private fun registerP2p() {
        if (p2pRegistered) return
        try {
            val pf = IntentFilter()
            pf.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            pf.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            pf.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(p2pReceiver, pf, Context.RECEIVER_EXPORTED)
            else registerReceiver(p2pReceiver, pf)
            p2pRegistered = true
        } catch (_: Throwable) {}
    }

    private fun unregisterP2p() {
        if (!p2pRegistered) return
        try { unregisterReceiver(p2pReceiver) } catch (_: Exception) {}
        p2pRegistered = false
    }

    private fun directScreen() {
        screen = 2
        initP2p()
        registerP2p()
        root.removeAllViews()
        root.addView(tv("اتصال مستقیم Wi-Fi Direct", 24f, blue).apply { typeface = Typeface.DEFAULT_BOLD })
        root.addView(tv("این صفحه را روی هر دو گوشی باز کنید. وقتی اسم گوشی دیگر ظاهر شد روی آن بزنید و در گوشی مقابل گزینه «قبول / Accept» را انتخاب کنید.", 14f, Color.LTGRAY))
        val st = tv("", 14f, cyan)
        directStatus = st
        root.addView(st)
        val pb = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        peerBox = pb
        root.addView(pb, LinearLayout.LayoutParams(-1, -2))
        root.addView(btn("🔄  جستجوی دوباره", blue, h = 64, sp = 17f) { discover() })
        root.addView(btn("قطع اتصال", card, h = 56, sp = 15f) { disconnectP2p() })
        root.addView(btn("بازگشت", card, h = 56, sp = 15f) { leaveDirect() })
        peers = emptyList()
        renderPeers()
        if (!p2pOn) setStatus("Wi-Fi گوشی خاموش است. آن را روشن کنید.") else discover()
        refreshConnection()
    }

    private fun leaveDirect() {
        val m = p2p
        val c = chan
        if (m != null && c != null) {
            try { m.stopPeerDiscovery(c, noop) } catch (_: Throwable) {}
        }
        unregisterP2p()
        home()
    }

    private fun setStatus(t: String) { directStatus?.text = t }

    private val permText = "مجوز لازم داده نشده. در تنظیمات برنامه، مجوز «دستگاه‌های نزدیک» یا «مکان» را فعال کنید."

    private fun failText(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "این گوشی Wi-Fi Direct را پشتیبانی نمی‌کند."
        WifiP2pManager.BUSY -> "سیستم مشغول است. چند لحظه بعد «جستجوی دوباره» را بزنید."
        else -> "شروع نشد. Wi-Fi و «مکان / Location» را روشن کنید و مجوزها را بدهید."
    }

    private fun discover() {
        val m = p2p
        val c = chan
        if (m == null || c == null) { setStatus("این گوشی Wi-Fi Direct را پشتیبانی نمی‌کند."); return }
        setStatus("در حال جستجوی گوشی‌های اطراف…")
        try {
            m.discoverPeers(c, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (!P2pState.connected) setStatus("جستجو فعال است. گوشی دیگر هم باید همین صفحه را باز کرده باشد.")
                }
                override fun onFailure(reason: Int) { setStatus(failText(reason)) }
            })
        } catch (_: SecurityException) { setStatus(permText) }
        catch (_: Throwable) { setStatus("جستجو شروع نشد.") }
    }

    private fun loadPeers() {
        val m = p2p
        val c = chan
        if (m == null || c == null) return
        try {
            m.requestPeers(c) { list ->
                try {
                    peers = list?.deviceList?.toList() ?: emptyList()
                    if (screen == 2) renderPeers()
                } catch (_: Throwable) {}
            }
        } catch (_: SecurityException) { setStatus(permText) }
        catch (_: Throwable) {}
    }

    private fun renderPeers() {
        val box = peerBox ?: return
        box.removeAllViews()
        if (peers.isEmpty()) {
            box.addView(tv("هنوز گوشی‌ای پیدا نشده…", 14f, Color.GRAY))
            return
        }
        for (d in peers) {
            val st = when (d.status) {
                WifiP2pDevice.CONNECTED -> "متصل"
                WifiP2pDevice.INVITED -> "در انتظار تأیید گوشی مقابل…"
                WifiP2pDevice.FAILED -> "ناموفق"
                WifiP2pDevice.UNAVAILABLE -> "در دسترس نیست"
                else -> "برای اتصال بزنید"
            }
            val name = if (d.deviceName.isNullOrEmpty()) d.deviceAddress else d.deviceName
            box.addView(btn("📱  $name\n$st", card, h = 72, sp = 17f, stroke = blue) { connectTo(d) })
        }
    }

    private fun connectTo(d: WifiP2pDevice) {
        val m = p2p
        val c = chan
        if (m == null || c == null) return
        try {
            val cfg = WifiP2pConfig()
            cfg.deviceAddress = d.deviceAddress
            cfg.wps.setup = WpsInfo.PBC
            setStatus("درخواست اتصال ارسال شد. در گوشی مقابل «قبول» را بزنید…")
            m.connect(c, cfg, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {}
                override fun onFailure(reason: Int) { setStatus(failText(reason)) }
            })
        } catch (_: SecurityException) { setStatus(permText) }
        catch (_: Throwable) { setStatus("اتصال شروع نشد.") }
    }

    private fun refreshConnection() {
        val m = p2p
        val c = chan
        if (m == null || c == null) return
        try {
            m.requestConnectionInfo(c) { info ->
                try {
                    P2pState.connected = info?.groupFormed == true
                    P2pState.isOwner = info?.isGroupOwner == true
                    P2pState.ownerIp = info?.groupOwnerAddress?.hostAddress
                    onLinkChanged()
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    private fun onLinkChanged() {
        updateLinkText()
        if (screen == 2) {
            if (P2pState.connected) setStatus("🟢 متصل شد. حالا یکی «اشتراک‌گذاری صفحه» و دیگری «مشاهده صفحه» را بزند.")
            loadPeers()
        }
    }

    private fun disconnectP2p() {
        val m = p2p
        val c = chan
        if (m != null && c != null) {
            try { m.cancelConnect(c, noop) } catch (_: Throwable) {}
            try { m.removeGroup(c, noop) } catch (_: Throwable) {}
        }
        P2pState.connected = false
        P2pState.isOwner = false
        P2pState.ownerIp = null
        setStatus("اتصال قطع شد.")
        updateLinkText()
    }
}

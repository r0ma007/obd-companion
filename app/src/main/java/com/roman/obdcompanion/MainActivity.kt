package com.roman.obdcompanion

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private lateinit var profile: Profile
    private lateinit var store: Store
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var statusView: TextView
    private lateinit var statusSubView: TextView
    private data class CardViews(val value: TextView, val sub: TextView)
    private lateinit var cards: MutableMap<String, CardViews>
    private lateinit var connectBtn: Button
    private lateinit var adapterBtn: Button
    private lateinit var demoBtn: Button
    private lateinit var fuelBarFill: View
    private lateinit var fuelBarEmpty: View
    private lateinit var customSensorsView: TextView
    private lateinit var customCard: LinearLayout
    private lateinit var bannerView: TextView
    private lateinit var emptyBox: LinearLayout
    private lateinit var mainBox: LinearLayout
    private lateinit var moreBox: LinearLayout
    private lateinit var moreBtn: Button
    private var cardBoxes: MutableMap<String, LinearLayout> = mutableMapOf()
    private val cardRows = mutableListOf<LinearLayout>()
    private lateinit var autoStartView: TextView
    private lateinit var parkingTab: ParkingTab
    private lateinit var vehicleScroll: ScrollView
    private lateinit var parkingScroll: View
    private lateinit var vehicleTabBtn: Button
    private lateinit var parkingTabBtn: Button
    private var parkingTabSelected = false
    private var cachedSensors: List<CustomSensor> = emptyList()
    private var sensorsLoadedAtMs = 0L
    private val night get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val bg get() = if (night) Color.parseColor("#10181A") else Color.parseColor("#F2F6F6")
    private val cardBg get() = if (night) Color.parseColor("#1B2629") else Color.WHITE
    private val textMain get() = if (night) Color.parseColor("#E8F0F0") else Color.parseColor("#14323A")
    private val textSub get() = if (night) Color.parseColor("#B4CCCF") else Color.parseColor("#47636A")
    private val teal = Color.parseColor("#0E6E6E")
    /** Accent TEXT color: dark teal on a dark card is 2.56:1 (unreadable,
     *  Roman 2026-12-21); bright mint at night is 10.5:1, deep teal on
     *  white 7.8:1 — both WCAG AA. Teal stays only as a background. */
    private val accent get() = if (night) Color.parseColor("#5EEAD4") else Color.parseColor("#0A5C5C")
    private val amber = Color.parseColor("#E8A33D")

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, radius: Int = 18): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(this); CrashLog.install(this)
        profile = Profile(this); store = Store(this)
        RefuelManager.migrateLegacyPending(this)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        buildUi()
        requestPermissionsIfNeeded()
        if (intent?.getBooleanExtra("open_parking", false) == true) selectTab(parking = true)
        if (intent?.getBooleanExtra("open_refuel", false) == true)
            handler.post { openRefuelFromIntent(intent) }
        maybeExplainLocationPermission()
                // Normal open starts tracking too (v1.3.2), not only
        // Automate/Tasker/ACL — unless the user stopped it manually
        // in this process, or this is a recreate (e.g. profile save).
        if (savedInstanceState == null) maybeStartOnOpen()
    }

    private fun maybeStartOnOpen() {
        if (!profile.autoStartOnBt || !profile.startOnOpen) return
        if (profile.adapterMac.isEmpty() || LiveState.serviceRunning) return
        if (LiveState.userStoppedTracking) return
        val ok = ObdService.start(this)
        profile.recordAutoStartAttempt(if (ok) "started" else "fgs_blocked", "app_open")
        LiveState.addLog("App opened -> auto-start ${if (ok) "started" else "BLOCKED"}")
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("open_parking", false)) selectTab(parking = true)
        if (intent.getBooleanExtra("open_refuel", false)) openRefuelFromIntent(intent)
    }
    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(refreshLoop); handler.post(refreshLoop)
        if (parkingTabSelected) parkingTab.onShow()
    }
    override fun onPause() {
        handler.removeCallbacks(refreshLoop)
        if (::parkingTab.isInitialized) parkingTab.onHide()
        super.onPause()
    }

    /** Two bottom tabs only (v1.4): רכב (OBD) and חניה. Opens on רכב. */
    private fun selectTab(parking: Boolean) {
        parkingTabSelected = parking
        if (parking && parkingScroll is android.widget.FrameLayout &&
            (parkingScroll as android.widget.FrameLayout).childCount == 0) {
            try {
                (parkingScroll as android.widget.FrameLayout).addView(parkingTab.view)
            } catch (e: Exception) {
                AppLog.log("Parking build failed: ${e.javaClass.simpleName}: ${e.message} @ " +
                    e.stackTrace.take(4).joinToString(" <- ") {
                        "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" })
                Toast.makeText(this, "שגיאה בפתיחת מסך החניה — הפרטים בלוג האבחון",
                    Toast.LENGTH_LONG).show()
            }
        }
        vehicleScroll.visibility = if (parking) View.GONE else View.VISIBLE
        parkingScroll.visibility = if (parking) View.VISIBLE else View.GONE
        vehicleTabBtn.background = rounded(if (parking) cardBg else teal, 14)
        vehicleTabBtn.setTextColor(if (parking) accent else Color.WHITE)
        tintIcon(vehicleTabBtn, if (parking) accent else Color.WHITE)
        parkingTabBtn.background = rounded(if (parking) teal else cardBg, 14)
        parkingTabBtn.setTextColor(if (parking) Color.WHITE else accent)
        tintIcon(parkingTabBtn, if (parking) Color.WHITE else accent)
        if (parking) parkingTab.onShow() else parkingTab.onHide()
        refresh()
    }

    /** One-time explanation before the location permission matters. */
    private fun maybeExplainLocationPermission() {
        val ps = ParkingStore(this)
        if (ps.locationPromptShown || ParkingManager.hasLocationPermission(this)) return
        ps.locationPromptShown = true
        parkingTab.explainPermission()
    }
    override fun onDestroy() {
        stopBleScan()
        handler.removeCallbacksAndMessages(null); super.onDestroy()
    }
    private var bleScanner: android.bluetooth.le.BluetoothLeScanner? = null
    private var bleCallback: ScanCallback? = null
    @SuppressLint("MissingPermission")
    private fun stopBleScan() {
        try { bleCallback?.let { bleScanner?.stopScan(it) } } catch (_: Exception) {}
        bleScanner = null; bleCallback = null
    }

    private val refreshLoop = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 1000) }
    }

    private fun tv(text: String, size: Float, color: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

    private fun button(text: String, primary: Boolean = false, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text; isAllCaps = false; textSize = 15f
            minHeight = dp(50)
            background = rounded(if (primary) teal else cardBg, 14)
            setTextColor(if (primary) Color.WHITE else accent)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8) }
        }

    /** Tint a button's compound icon to match its text (drawables are
     *  dark teal, invisible on dark cards at night). */
    private fun tintIcon(b: Button, color: Int) {
        b.compoundDrawablesRelative.filterNotNull().forEach { it.setTint(color) }
    }

    private fun card(title: String): Pair<LinearLayout, CardViews> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(cardBg)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            elevation = dp(2).toFloat()
            minimumHeight = dp(92) // uniform card heights in a row
        }
        box.addView(tv(title, 13f, textSub, bold = true))
        val value = tv("—", 21f, textMain, bold = true).apply { maxLines = 1; typeface = Typeface.MONOSPACE }
        box.addView(value)
        val sub = tv("", 12.5f, textSub).apply { maxLines = 1 }
        box.addView(sub)
        return box to CardViews(value, sub)
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(24))
            setBackgroundColor(bg)
        }
        // Compressed header: name + status in one card (v1.5).
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = rounded(teal)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        statusView = tv("מנותק", 18f, Color.WHITE, bold = true)
        statusCard.addView(statusView)
        statusSubView = tv("", 12.5f, Color.parseColor("#CFE8E8"))
        statusCard.addView(statusSubView)
        root.addView(statusCard)
        // One priority banner only (codes > low fuel > paid parking > failure).
        bannerView = tv("", 14f, textMain, bold = true).apply {
            background = rounded(if (night) Color.parseColor("#3A2E18") else Color.parseColor("#FBEED3"), 14)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
        }
        root.addView(bannerView)
        autoStartView = tv("", 12.5f, textSub).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        }
        root.addView(autoStartView)

        // Guided empty state before an adapter is chosen.
        emptyBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = rounded(cardBg)
            setPadding(dp(16), dp(14), dp(16), dp(14)); elevation = dp(2).toFloat()
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
            addView(tv("מתחילים בשני צעדים", 17f, textMain, bold = true))
            addView(tv("1. חבר את מתאם ה־OBD לרכב והדלק סוויץ׳.\n2. בחר את המתאם כאן. אחר כך המעקב יתחיל לבד בכניסה לרכב.",
                14f, textSub))
        }
        emptyBox.addView(button("בחר מתאם Bluetooth / BLE", primary = true) { adapterPicker() })
        emptyBox.addView(button("נסה הדגמה בלי רכב") { toggleTracking(demo = true) })
        root.addView(emptyBox)

        mainBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(mainBox)

        connectBtn = button("התחל מעקב", primary = true) { toggleTracking(demo = false) }
        mainBox.addView(connectBtn)

        // Main fuel card with gauge and range inside it.
        cards = mutableMapOf(); cardBoxes = mutableMapOf()
        val (fuelBox, fuelViews) = card("דלק במיכל")
        cards["fuel"] = fuelViews; cardBoxes["fuel"] = fuelBox
        fuelViews.value.textSize = 30f
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(if (night) Color.parseColor("#2A3A3E") else Color.parseColor("#DCE8E8"), 8)
            layoutParams = LinearLayout.LayoutParams(-1, dp(12)).apply { topMargin = dp(8) }
        }
        fuelBarFill = View(this).apply { background = rounded(teal, 8) }
        fuelBarEmpty = View(this)
        bar.addView(fuelBarFill, LinearLayout.LayoutParams(0, -1, 0f))
        bar.addView(fuelBarEmpty, LinearLayout.LayoutParams(0, -1, 100f))
        fuelBox.addView(bar)
        fuelBox.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        mainBox.addView(fuelBox)

        val titles = listOf(
            "sinceKm" to "ק״מ מאז תדלוק", "consumption" to "צריכה מאז תדלוק",
            "odo" to "קילומטראז׳ כולל", "codes" to "קודי שגיאה",
            "speed" to "מהירות", "engine" to "מנוע",
            "session" to "נסיעה נוכחית"
        )
        var i = 0
        while (i < titles.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
            }
            cardRows += row
            for (j in 0..1) {
                if (i + j >= titles.size) break
                val (key, title) = titles[i + j]
                val (box, value) = card(title)
                cards[key] = value; cardBoxes[key] = box
                box.layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (j == 0) marginEnd = dp(6) else marginStart = dp(6)
                }
                if (key == "codes") box.setOnClickListener { showCodes() }
                row.addView(box)
            }
            mainBox.addView(row); i += 2
        }

        // Frequent actions only; everything else under "עוד".
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) }
        }
        actionRow.addView(button("תדלקתי") { refuelDialog() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6); topMargin = dp(8) }
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_fuel, 0, 0, 0)
            compoundDrawablePadding = dp(8)
        })
        actionRow.addView(button("חניתי פה") {
            selectTab(parking = true); parkingTab.manualPark()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6); topMargin = dp(8) }
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_pin, 0, 0, 0)
            compoundDrawablePadding = dp(8)
        })
        mainBox.addView(actionRow)

        moreBtn = button("עוד: הגדרות, היסטוריה, אבחון…") {
            moreBox.visibility = if (moreBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        mainBox.addView(moreBtn)
        moreBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
        }
        mainBox.addView(moreBox)
        moreBox.addView(button("הגדרות") { profileDialog() })
        moreBox.addView(button("היסטוריית תדלוקים ונסיעות") { showHistory() })
        moreBox.addView(button("חיפוש PID — סריקה, מעקב חי וניסוי מודרך") {
            startActivity(Intent(this, ExplorerActivity::class.java))
        }.apply {
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
            compoundDrawablePadding = dp(8)
        })
        adapterBtn = button("בחר מתאם Bluetooth / BLE") { adapterPicker() }
        moreBox.addView(adapterBtn)
        demoBtn = button("מצב הדגמה (בלי רכב)") { toggleTracking(demo = true) }
        moreBox.addView(demoBtn)
        customSensorsView = tv("", 14f, textMain)
        customCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = rounded(cardBg)
            setPadding(dp(14), dp(12), dp(14), dp(12)); elevation = dp(2).toFloat()
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
            visibility = View.GONE
        }
        customCard.addView(tv("החיישנים שלי (מחיפוש PID)", 13f, textSub, bold = true))
        customCard.addView(customSensorsView)
        moreBox.addView(customCard)
        moreBox.addView(button("אבחון — נתונים נתמכים ולוג") { showDiagnostics() })
        moreBox.addView(button("Tasker, Automate והפעלה אוטומטית — מדריך") { showTaskerHelp() })

        vehicleScroll = ScrollView(this).apply { setBackgroundColor(bg); addView(root) }
        parkingTab = ParkingTab(this)
        // v1.6.2: build the parking map lazily on first entry, not at
        // app open, so a map/overlay failure cannot crash startup on
        // the vehicle tab. Placeholder until then.
        parkingScroll = android.widget.FrameLayout(this).apply { visibility = View.GONE }
        val content = android.widget.FrameLayout(this).apply {
            addView(vehicleScroll)
            addView(parkingScroll)
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        vehicleTabBtn = button("רכב") { selectTab(parking = false) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply { marginEnd = dp(4) }
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_car, 0, 0, 0)
            compoundDrawablePadding = dp(8); contentDescription = "לשונית רכב"
        }
        parkingTabBtn = button("חניה") { selectTab(parking = true) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply { marginStart = dp(4) }
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_parking, 0, 0, 0)
            compoundDrawablePadding = dp(8); contentDescription = "לשונית חניה"
        }
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(bg)
            setPadding(dp(12), dp(6), dp(12), dp(10))
            addView(vehicleTabBtn); addView(parkingTabBtn)
        }
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(bg)
            addView(content); addView(tabBar)
        }
        // targetSdk 36 is edge-to-edge: without insets the header card
        // slides under the status bar (screenshot 2026-12-21).
        ViewCompat.setOnApplyWindowInsetsListener(outer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(outer)
        // Static action icons match accent text in both modes.
        fun tintAll(v: View) {
            if (v is Button) tintIcon(v, if (v.currentTextColor == Color.WHITE) Color.WHITE else accent)
            if (v is ViewGroup) for (i in 0 until v.childCount) tintAll(v.getChildAt(i))
        }
        tintAll(outer)
        selectTab(parking = false)
    }

    private fun fmt(v: Double?, digits: Int = 0, suffix: String = ""): String =
        if (v == null) "—" else "%.${digits}f%s".format(v, suffix)

    /** Number+unit with bidi isolation (RTL order fix, v1.5.1). */
    private fun nu(v: Double?, digits: Int, unit: String): String =
        UiLogic.numUnit("${fmt(v, digits)} $unit")

    private fun refresh() {
        if (!::statusView.isInitialized) return
        val s = LiveState
        val now = System.currentTimeMillis()
        val known = UiLogic.lastKnown(s.fuelLiters, s.odometerKm, s.lastUpdateMs,
            profile.lastFuelLiters, profile.lastOdometerKm,
            profile.lastKnownAtMs, s.connected || s.demo, profile.tankLiters,
            profile.sensorFullLiters)
        val agoSec = if (s.lastUpdateMs > 0) (now - s.lastUpdateMs) / 1000 else -1
        statusView.text = when {
            s.demo && s.serviceRunning -> "הדגמה פעילה — נתונים מדומים"
            s.connected -> "מחובר לרכב ✓"
            s.serviceRunning -> s.status
            else -> "מנותק" + if (known.atMs > 0) " · " + UiLogic.updatedText(known.atMs, now) else ""
        }
        statusSubView.text = when {
            s.serviceRunning && agoSec >= 30 ->
                "לא עודכן כבר ${agoSec / 60} דק׳ — ייתכן שהחיבור נתקע"
            s.connected -> listOf(
                profile.vehicleName,
                s.adapterLabel.takeIf { it.isNotEmpty() }?.let { "מתאם $it" },
                if (agoSec >= 0) "עודכן לפני $agoSec שנ׳" else null
            ).filterNotNull().joinToString(" · ")
            else -> profile.vehicleName + " · המעקב יתחיל לבד בכניסה לרכב"
        }
        // Auto-start line only on failure, in human words.
        val autoFailed = profile.diagLastResult in listOf("fgs_blocked", "no_adapter") &&
            !s.serviceRunning && profile.adapterMac.isNotEmpty()
        autoStartView.visibility = if (autoFailed) View.VISIBLE else View.GONE
        if (autoFailed) autoStartView.text =
            "ההפעלה האוטומטית לא הצליחה: ${autoStartResultText()}. אפשר להתחיל ידנית."
        // Single priority banner.
        val activeParking = ParkingStore(this).active()
        val totalCodes = s.storedDtcs.size + s.pendingDtcs.size + s.permanentDtcs.size
        val banner = UiLogic.banner(totalCodes, s.milOn == true, known.pct,
            activeParking?.paid == PaidState.PAID, autoFailed)
        bannerView.visibility = if (banner == UiLogic.Banner.NONE) View.GONE else View.VISIBLE
        bannerView.text = when (banner) {
            UiLogic.Banner.CODES -> "יש $totalCodes קודי שגיאה — לחץ לפירוט"
            UiLogic.Banner.LOW_FUEL -> "דלק נמוך: ${nu(known.liters, 1, "ל׳")}"
            UiLogic.Banner.PAID_PARKING -> "חניה בתשלום רצה · " +
                ParkingLogic.formatElapsed(activeParking!!.elapsedMs(now))
            UiLogic.Banner.AUTOSTART_FAIL -> "המעקב לא התחיל לבד — בדוק סוויץ׳ ומתאם"
            UiLogic.Banner.NONE -> ""
        }
        // No refuel banner (v1.6 zero-touch): a recorded refuel is a
        // normal record, never a task overriding safety banners.
        bannerView.setOnClickListener(when (banner) {
            UiLogic.Banner.CODES -> View.OnClickListener { showCodes() }
            UiLogic.Banner.PAID_PARKING -> View.OnClickListener { selectTab(parking = true) }
            else -> null
        })
        // Guided empty state replaces the dashboard before adapter choice.
        val noAdapter = profile.adapterMac.isEmpty() && !s.serviceRunning
        emptyBox.visibility = if (noAdapter) View.VISIBLE else View.GONE
        mainBox.visibility = if (noAdapter) View.GONE else View.VISIBLE
        connectBtn.text = if (s.serviceRunning && !s.demo) "עצור מעקב" else "התחל מעקב"
        connectBtn.contentDescription = connectBtn.text
        adapterBtn.isEnabled = !s.serviceRunning
        adapterBtn.alpha = if (s.serviceRunning) 0.45f else 1f
        demoBtn.text = if (s.demo && s.serviceRunning) "עצור הדגמה" else "מצב הדגמה (בלי רכב)"
        // Speed/engine are noise when disconnected: hide those cards.
        val live = s.connected || s.demo
        cardBoxes["speed"]?.visibility = if (live) View.VISIBLE else View.GONE
        cardBoxes["engine"]?.visibility = if (live) View.VISIBLE else View.GONE
        cardBoxes["session"]?.visibility = if (s.serviceRunning) View.VISIBLE else View.GONE
        cardRows.forEach { row ->
            var any = false
            for (k in 0 until row.childCount) if (row.getChildAt(k).visibility == View.VISIBLE) any = true
            row.visibility = if (any) View.VISIBLE else View.GONE
        }
        // Km since refuel derived from the odometer (v1.6); the
        // accumulated counter is only a no-odometer fallback.
        // Consumption: latest refuel liters over odometer segment;
        // no integration fallback (deleted in 1.6).
        val refs = store.refuels(50)
        val lastRefuel = refs.firstOrNull()
        val km = RefuelLogic.kmSinceRefuel(known.odometerKm, lastRefuel?.odometerKm,
            profile.distSinceRefuelKm)
        // True consumption, full-to-full (v1.8.2): pump liters since
        // the previous full fill (partials included) over km between
        // the full fills; appears after the second full fill.
        val l100 = RefuelLogic.fullToFullConsumption(refs)
        val rangeKm = if (l100 != null && known.liters != null) known.liters / l100 * 100 else null
        cards["fuel"]?.let { c ->
            c.value.text = when {
                known.pct != null ->
                    "${nu(known.liters, 1, "ל׳")} · ${UiLogic.numUnit(fmt(known.pct, 0, "%"))}"
                known.liters != null -> nu(known.liters, 1, "ל׳")
                else -> "—"
            }
            c.value.alpha = if (known.stale) 0.65f else 1f
            c.value.contentDescription = if (known.pct != null)
                "דלק במיכל, ${fmt(known.liters, 1)} ליטר, ${fmt(known.pct, 0)} אחוז" else "דלק במיכל, ממתין לקריאה"
            c.sub.text = listOfNotNull(
                if (known.stale && known.atMs > 0) UiLogic.updatedText(known.atMs, now) else null,
                known.missingLiters?.let {
                    if (it < 0.5) "מלא" else "חסר למלא: כ־${nu(it, 0, "ל׳")}" },
                rangeKm?.let { "טווח כ־${nu(it, 0, "ק״מ")}" },
                if (known.pct == null) "ממתין לקריאת דלק מהרכב" else null
            ).joinToString(" · ")
            val pct = (known.pct ?: 0.0).coerceIn(0.0, 100.0).toFloat()
            (fuelBarFill.layoutParams as LinearLayout.LayoutParams).weight = pct
            (fuelBarEmpty.layoutParams as LinearLayout.LayoutParams).weight = 100f - pct
            fuelBarFill.setBackgroundColor(if (pct in 0.1f..15f) amber else teal)
            fuelBarFill.requestLayout()
        }
        cards["sinceKm"]?.let { c ->
            c.value.text = nu(km, 1, "ק״מ")
            c.sub.text = if (lastRefuel != null)
                "תדלוק אחרון ${fmtTime(lastRefuel.at)}" else "עדיין לא נרשם תדלוק"
        }
        cards["consumption"]?.let { c ->
            c.value.text = if (l100 != null) nu(l100, 1, "ל׳/100ק״מ") else "—"
            c.sub.text = when {
                l100 != null -> "${nu(100 / l100, 1, "ק״מ לליטר")} · ממלא למלא"
                refs.none { it.full } -> "תופיע אחרי שני תדלוקים מלאים"
                refs.count { it.full } < 2 ->
                    "תופיע אחרי התדלוק המלא הבא (${nu(km, 0, "ק״מ")} מאז תדלוק)"
                else -> "תקן ליטרים מהמשאבה כדי לחשב צריכה אמיתית"
            }
        }
        cards["odo"]?.let { c ->
            c.value.text = if (known.odometerKm != null)
                UiLogic.numUnit("%,.0f ק״מ".format(java.util.Locale.US, known.odometerKm)) else "—"
            c.value.alpha = if (known.stale) 0.65f else 1f
            c.sub.text = if (known.stale && known.atMs > 0) UiLogic.updatedText(known.atMs, now)
                else s.odometerSource.ifEmpty { "ממתין לקריאה מהרכב" }
        }
        cards["speed"]?.let { c ->
            c.value.text = nu(s.speedKmh, 0, "קמ״ש")
            c.sub.text = "סל״ד ${UiLogic.numUnit(fmt(s.rpm, 0))}"
        }
        cards["engine"]?.let { c ->
            val coolantFresh = s.coolantC != null && now - s.coolantAtMs < 60_000L
            val voltageFresh = s.voltage != null && now - s.voltageAtMs < 60_000L
            c.value.text = if (coolantFresh) UiLogic.numUnit("${fmt(s.coolantC, 0)}°C") else "—"
            c.sub.text = when {
                voltageFresh -> "מתח טעינה ${UiLogic.numUnit(fmt(s.voltage, 1) + "V")}"
                coolantFresh -> "טמפרטורת מנוע"
                else -> "ממתין לקריאה מהרכב"
            }
        }
        cards["codes"]?.let { c ->
            c.value.text = when {
                !live -> "—"
                totalCodes == 0 -> "אין קודים ✓"
                else -> "$totalCodes קודים"
            }
            c.sub.text = when {
                s.milOn == true -> "נורת מנוע דולקת"
                live -> "לחץ לפירוט"
                else -> "ממתין לחיבור"
            }
        }
        cards["session"]?.let { c ->
            c.value.text = nu(s.sessionKm, 1, "ק״מ")
            c.sub.text = "דלק בנסיעה ${nu(s.sessionFuelL, 2, "ל׳")}"
        }
        if (::parkingTabBtn.isInitialized) {
            parkingTabBtn.text = if (activeParking?.paid == PaidState.PAID)
                "חניה · " + ParkingLogic.formatElapsed(activeParking.elapsedMs(now))
            else "חניה"
        }
        if (::customSensorsView.isInitialized) {
            val nowMs = System.currentTimeMillis()
            if (nowMs - sensorsLoadedAtMs > 10_000) {
                sensorsLoadedAtMs = nowMs
                cachedSensors = try { store.customSensors() } catch (_: Exception) { emptyList() }
            }
            customCard.visibility = if (cachedSensors.isEmpty()) View.GONE else View.VISIBLE
            if (cachedSensors.isNotEmpty()) customSensorsView.text =
                cachedSensors.joinToString("\n") { sensor ->
                    "• ${sensor.name}: ${s.customValues[sensor.id.toString()] ?: "ממתין למעקב…"}"
                }
        }
    }

    private fun fmtTime(ms: Long): String =
        if (ms <= 0) "אף פעם" else SimpleDateFormat("dd/MM HH:mm", Locale("he")).format(Date(ms))

    private fun autoStartResultText(): String = when (profile.diagLastResult) {
        "started" -> "המעקב התחיל"
        "fgs_blocked" -> "Android חסם הפעלה מהרקע"
        "disabled" -> "לא הופעל כי ההגדרה כבויה"
        "adapter_mismatch" -> "התחבר מכשיר Bluetooth אחר, לא המתאם"
        "no_adapter" -> "לא נבחר מתאם"
        else -> "עדיין לא היה ניסיון"
    }

    /** Short one-liner for the main screen; full detail in diagnostics. */
    private fun autoStartShortText(): String {
        val state = if (profile.autoStartOnBt) "מופעלת" else "כבויה"
        val mark = if (profile.diagLastResult == "started") " ✓" else ""
        return "הפעלה אוטומטית $state · ניסיון אחרון ${fmtTime(profile.diagLastAttemptAtMs)}$mark"
    }

    /** Full auto-start + stop/crash diagnostics for profile/diagnostics. */
    private fun autoStartDiagText(): String {
        val state = if (profile.autoStartOnBt) "מופעלת" else "כבויה"
        val source = when (profile.diagLastSource) {
            "acl" -> "חיבור מתאם"
            "external" -> "Tasker/Automate/קיצור"
            "app_open" -> "פתיחת האפליקציה"
            else -> ""
        }
        val stop = when (profile.diagLastStopReason) {
            "user" -> "עצירה ידנית"
            "auto_stop" -> "כיבוי אוטומטי אחרי ניתוק"
            "external" -> "עצירה חיצונית (Tasker/Automate)"
            "error" -> "שגיאת שירות"
            "destroy" -> "השירות נסגר"
            else -> ""
        }
        return buildString {
            append("הפעלה אוטומטית: $state · אירוע חיבור אחרון: ${fmtTime(profile.diagLastAclAtMs)}")
            append(" · ניסיון אחרון: ${fmtTime(profile.diagLastAttemptAtMs)}")
            if (source.isNotEmpty()) append(" ($source)")
            append(" — ${autoStartResultText()}")
            if (stop.isNotEmpty())
                append("\nעצירה אחרונה: ${fmtTime(profile.diagLastStopAtMs)} — $stop")
            if (profile.diagLastCrash.isNotEmpty())
                append("\nקריסה אחרונה: ${fmtTime(profile.diagLastCrashAtMs)} — ${profile.diagLastCrash}")
        }
    }

    /** Offer battery exemption once, when auto-start becomes relevant. */
    private fun maybePromptBatteryExemption() {
        if (profile.batteryPromptShown) return
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) { profile.batteryPromptShown = true; return }
        profile.batteryPromptShown = true
        AlertDialog.Builder(this).setTitle("הפעלה אוטומטית אמינה יותר")
            .setMessage("כדי שהמעקב יתחיל לבד בכניסה לרכב, מומלץ לאשר לאפליקציה לרוץ בלי הגבלת סוללה. לאשר עכשיו?")
            .setPositiveButton("אשר") { _, _ -> requestBatteryExemption() }
            .setNegativeButton("לא עכשיו", null).show()
    }

    /** Adapter chosen: auto-start defaults on (unless explicitly turned off). */
    private fun onAdapterChosen(name: String) {
        if (!profile.autoStartChosenExplicitly) profile.autoStartOnBt = true
        Toast.makeText(this, "נבחר $name", Toast.LENGTH_SHORT).show(); refresh()
        if (profile.autoStartOnBt) maybePromptBatteryExemption()
    }

    private fun toggleTracking(demo: Boolean) {
        if (LiveState.serviceRunning && LiveState.demo == demo) {
            ObdService.stop(this, manual = true); refresh(); return
        }
        if (LiveState.serviceRunning) ObdService.stop(this, manual = true)
        if (!demo && profile.adapterMac.isEmpty()) {
            Toast.makeText(this, "קודם בחר מתאם", Toast.LENGTH_LONG).show(); adapterPicker(); return
        }
        requestPermissionsIfNeeded()
        ObdService.start(this, demo)
        Toast.makeText(this, if (demo) "הדגמה התחילה" else "המעקב התחיל ברקע", Toast.LENGTH_SHORT).show()
    }

    // ---------- adapter picker ----------
    @SuppressLint("MissingPermission")
    private fun adapterPicker() {
        requestPermissionsIfNeeded()
        val items = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null) { Toast.makeText(this, "אין Bluetooth במכשיר", Toast.LENGTH_LONG).show(); return }
        try {
            for (d in adapter.bondedDevices ?: emptySet()) {
                val name = try { d.name } catch (e: SecurityException) { null } ?: "ללא שם"
                items += "$name\n${d.address} · Bluetooth רגיל"
                actions += {
                    profile.adapterName = name; profile.adapterMac = d.address; profile.adapterTransport = "classic"
                    onAdapterChosen(name)
                }
            }
        } catch (e: SecurityException) { }
        items += "סריקת מתאמי BLE…"
        actions += { bleScan() }
        if (items.size == 1) {
            items.add(0, "אין מכשירים מזווגים — זווג את המתאם בהגדרות Bluetooth של Android קודם")
            actions.add(0) { }
        }
        AlertDialog.Builder(this)
            .setTitle("בחירת מתאם OBD")
            .setItems(items.toTypedArray()) { _, which -> actions.getOrNull(which)?.invoke() }
            .setNegativeButton("ביטול", null).show()
    }

    @SuppressLint("MissingPermission")
    private fun bleScan() {
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) { Toast.makeText(this, "BLE לא זמין", Toast.LENGTH_LONG).show(); return }
        val found = LinkedHashMap<String, String>()
        Toast.makeText(this, "סורק BLE במשך 8 שניות…", Toast.LENGTH_LONG).show()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = try { result.device.name } catch (e: SecurityException) { null }
                    ?: result.scanRecord?.deviceName ?: return
                found[result.device.address] = name
            }
        }
        bleScanner = scanner; bleCallback = cb
        try { scanner.startScan(cb) } catch (e: SecurityException) {
            Toast.makeText(this, "חסרה הרשאת Bluetooth", Toast.LENGTH_LONG).show(); return
        }
        handler.postDelayed({
            stopBleScan()
            if (isDestroyed || isFinishing) return@postDelayed
            if (found.isEmpty()) {
                Toast.makeText(this, "לא נמצאו מתאמי BLE. ודא שהמתאם מחובר לרכב והסוויץ׳ דלוק", Toast.LENGTH_LONG).show()
                return@postDelayed
            }
            val labels = found.entries.map { "${it.value}\n${it.key} · BLE" }.toTypedArray()
            val entries = found.entries.toList()
            AlertDialog.Builder(this).setTitle("מתאמי BLE שנמצאו")
                .setItems(labels) { _, which ->
                    val e = entries[which]
                    profile.adapterName = e.value; profile.adapterMac = e.key; profile.adapterTransport = "ble"
                    onAdapterChosen(e.value)
                }.setNegativeButton("ביטול", null).show()
        }, 8000)
    }

    // ---------- dialogs ----------
    private fun input(label: String, value: String, numeric: Boolean = true): Pair<TextView, EditText> {
        val labelView = tv(label, 13f, textSub, bold = true)
        val edit = EditText(this).apply {
            setText(value); setTextColor(textMain)
            if (numeric) inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
        }
        return labelView to edit
    }
    private fun dialogScroll(views: List<View>): ScrollView {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8)) }
        views.forEach { box.addView(it) }
        return ScrollView(this).apply { addView(box) }
    }
    private fun textDialog(title: String, body: String, extraButton: Pair<String, () -> Unit>? = null) {
        val b = AlertDialog.Builder(this).setTitle(title)
            .setView(dialogScroll(listOf(tv(body, 15f, textMain))))
            .setPositiveButton("סגור", null)
        if (extraButton != null) b.setNeutralButton(extraButton.first) { _, _ -> extraButton.second() }
        b.show()
    }

    /**
     * One optional price field with a total/per-liter toggle (v1.6):
     * type what is on the receipt, the other value derives live from
     * the liters. Total paid is stored as the source of truth.
     * Empty is fine and never blocks saving.
     */
    private class PriceField(
        val views: List<View>,
        val totalCost: (liters: Double) -> Double,
        val touched: () -> Boolean
    )

    private fun priceField(litersEdit: EditText, initialTotal: Double,
                           initialPerLiter: Double): PriceField {
        val storeRef = RefuelStore(this)
        var modeTotal = when {
            initialTotal > 0 -> true
            initialPerLiter > 0 -> false
            else -> storeRef.priceModeTotal
        }
        var touched = false
        val label = tv("", 13f, textSub, bold = true)
        val edit = EditText(this).apply {
            setTextColor(textMain)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(when {
                initialTotal > 0 -> "%.2f".format(Locale.US, initialTotal)
                initialPerLiter > 0 -> "%.2f".format(Locale.US, initialPerLiter)
                else -> ""
            })
        }
        val derived = tv("", 12.5f, textSub)
        fun refreshLabel() {
            label.text = if (modeTotal) "סכום כולל ₪ (אופציונלי)" else "מחיר לליטר ₪ (אופציונלי)"
            val liters = litersEdit.text.toString().toDoubleOrNull() ?: 0.0
            val v = edit.text.toString().toDoubleOrNull() ?: 0.0
            derived.text = when {
                v <= 0 || liters <= 0 -> ""
                modeTotal -> "מחיר לליטר: ${"%.2f".format(RefuelLogic.perLiterFromTotal(v, liters))} ₪"
                else -> "סכום כולל: ${"%.2f".format(RefuelLogic.totalFromPerLiter(v, liters))} ₪"
            }
        }
        val toggle = button("החלף: סכום כולל / מחיר לליטר") {
            // Convert the typed value so switching mode keeps the price.
            val liters = litersEdit.text.toString().toDoubleOrNull() ?: 0.0
            val v = edit.text.toString().toDoubleOrNull() ?: 0.0
            if (v > 0 && liters > 0) {
                val converted = if (modeTotal) RefuelLogic.perLiterFromTotal(v, liters)
                    else RefuelLogic.totalFromPerLiter(v, liters)
                edit.setText("%.2f".format(Locale.US, converted))
            }
            modeTotal = !modeTotal
            storeRef.priceModeTotal = modeTotal
            refreshLabel()
        }
        val watcher = object : TextWatcher {
            override fun afterTextChanged(e: Editable?) { refreshLabel() }
            override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
        }
        edit.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(e: Editable?) { touched = true; refreshLabel() }
            override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
        })
        litersEdit.addTextChangedListener(watcher)
        refreshLabel()
        return PriceField(listOf(label, edit, derived, toggle),
            totalCost = { liters ->
                val v = edit.text.toString().toDoubleOrNull() ?: 0.0
                if (v <= 0) 0.0 else if (modeTotal) v
                    else RefuelLogic.totalFromPerLiter(v, liters)
            },
            touched = { touched })
    }

    private fun openRefuelFromIntent(intent: Intent) {
        val id = intent.getLongExtra(RefuelManager.EXTRA_REFUEL_ID, -1L)
        val rec = if (id >= 0) store.refuelById(id) else store.refuels(1).firstOrNull()
        if (rec == null) {
            Toast.makeText(this, "אין תדלוק לתיקון", Toast.LENGTH_SHORT).show(); return
        }
        editRefuelDialog(rec)
    }

    /** Manual entry: liters required, price optional, no odometer field. */
    private fun refuelDialog() {
        val liters = input("ליטרים שתודלקו (מהמשאבה)", "")
        val price = priceField(liters.second, 0.0, 0.0)
        val fullBox = check("תדלוק מלא (לא חלקי)", true) {}
        AlertDialog.Builder(this).setTitle("תדלוק")
            .setView(dialogScroll(listOf(liters.first, liters.second) + price.views + fullBox +
                tv("תדלוק שזוהה אוטומטית לא צריך הזנה — זה רק לתדלוק שלא זוהה.", 12.5f, textSub)))
            .setPositiveButton("שמור") { _, _ ->
                val l = liters.second.text.toString().toDoubleOrNull()
                if (l == null || l <= 0 || l > 200) {
                    Toast.makeText(this, "ליטרים חייבים להיות מספר חיובי — לא נשמר", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if (l > profile.tankLiters) {
                    AlertDialog.Builder(this).setTitle("הערך נראה חריג")
                        .setMessage("הזנת ${"%.1f".format(l)} ליטר במיכל של ${"%.0f".format(profile.tankLiters)}. בטוח?")
                        .setPositiveButton("כן, שמור") { _, _ -> saveManualRefuel(l, price.totalCost(l), fullBox.isChecked) }
                        .setNegativeButton("בטל", null).show()
                    return@setPositiveButton
                }
                saveManualRefuel(l, price.totalCost(l), fullBox.isChecked)
            }.setNegativeButton("ביטול", null).show()
        liters.second.requestFocus()
    }

    private fun saveManualRefuel(liters: Double, totalCost: Double, full: Boolean) {
        RefuelManager.manualEntry(this, liters, totalCost, full = full)
        Toast.makeText(this, "התדלוק נשמר", Toast.LENGTH_SHORT).show(); refresh()
    }

    /** Correct/edit any record, any time — no pending window. */
    private fun editRefuelDialog(rec: Refuel) {
        val df = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("he"))
        val liters = input("ליטרים בפועל (מהמשאבה)",
            if (rec.confirmed) trimNum(rec.liters)
            else "%.1f".format(Locale.US, RefuelLogic.roundHalf(rec.liters)))
        val price = priceField(liters.second, rec.totalCost, rec.pricePerLiter)
        val fullBox = check("תדלוק מלא (לא חלקי)", rec.full) {}
        val info = buildString {
            append(df.format(Date(rec.at)))
            if (rec.auto && !rec.confirmed) append(" · הערכה אוטומטית")
            if (rec.odometerKm > 0)
                append(" · קילומטראז׳ %,.0f".format(Locale.US, rec.odometerKm))
        }
        AlertDialog.Builder(this)
            .setTitle(if (rec.auto && !rec.confirmed)
                "נרשם תדלוק של כ־${"%.1f".format(Locale.US, RefuelLogic.roundHalf(rec.liters))} ליטר"
                else "עריכת תדלוק")
            .setView(dialogScroll(listOf(tv(info, 13f, textSub),
                liters.first, liters.second) + price.views + fullBox))
            .setPositiveButton("שמור תיקון") { _, _ ->
                val l = liters.second.text.toString().toDoubleOrNull()
                if (l == null || l <= 0 || l > 200) {
                    Toast.makeText(this, "ליטרים חייבים להיות מספר חיובי", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                // Untouched price field + existing total: total paid
                // does not change when liters are corrected.
                val total = if (price.touched()) price.totalCost(l) else rec.totalOrDerived
                RefuelManager.correctRecord(this, rec.id, l, total, full = fullBox.isChecked)
                Toast.makeText(this, "התדלוק תוקן", Toast.LENGTH_SHORT).show(); refresh()
            }
            .setNeutralButton("לא תדלוק — מחק") { _, _ ->
                AlertDialog.Builder(this).setTitle("למחוק את רשומת התדלוק?")
                    .setMessage("הרשומה תימחק והמונים יחושבו מחדש מהתדלוק הקודם.")
                    .setPositiveButton("מחק") { _, _ ->
                        RefuelManager.deleteRecord(this, rec.id); refresh()
                    }.setNegativeButton("בטל", null).show()
            }
            .setNegativeButton("סגור", null).show()
        liters.second.requestFocus()
    }

    private fun trimNum(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else "%.2f".format(v)

    private fun showCodes() {
        val s = LiveState
        fun section(title: String, codes: List<String>): String =
            if (codes.isEmpty()) "$title: אין\n" else "$title:\n" + codes.joinToString("\n") { "• $it — ${Dtc.describe(it)}" } + "\n"
        val body = if (!s.connected && !s.demo) "לא מחובר לרכב. התחל מעקב כדי לקרוא קודים."
        else buildString {
            append(if (s.milOn == true) "נורת מנוע דולקת\n\n" else "נורת מנוע כבויה\n\n")
            append(section("קודים מאוחסנים", s.storedDtcs)); append("\n")
            append(section("קודים ממתינים", s.pendingDtcs)); append("\n")
            append(section("קודים קבועים", s.permanentDtcs))
            append("\nOBD תקני מכסה בעיקר מנוע ופליטות. תקלות ABS/כריות/גיר עשויות לא להופיע.")
        }
        val b = AlertDialog.Builder(this).setTitle("קודי שגיאה")
            .setView(dialogScroll(listOf(tv(body, 15f, textMain))))
            .setPositiveButton("סגור", null)
        if (s.connected || s.demo) {
            b.setNeutralButton("רענן") { _, _ -> ObdService.requestDtcRefresh = true; Toast.makeText(this, "מרענן…", Toast.LENGTH_SHORT).show() }
            b.setNegativeButton("מחק קודים") { _, _ ->
                AlertDialog.Builder(this).setTitle("למחוק קודי שגיאה?")
                    .setMessage("המחיקה מכבה את נורת המנוע ומוחקת נתוני אבחון. התקלה עצמה לא מתוקנת. להמשיך?")
                    .setPositiveButton("מחק") { _, _ -> ObdService.requestClearCodes = true }
                    .setNegativeButton("ביטול", null).show()
            }
        }
        b.show()
    }

    private fun showHistory() {
        val df = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("he"))
        val refs = store.refuels()
        val lines = refs.mapIndexed { i, r ->
            buildString {
                append("${df.format(Date(r.at))} — ")
                if (r.auto && !r.confirmed)
                    append("כ־${"%.1f".format(RefuelLogic.roundHalf(r.liters))} ל׳ (הערכה)")
                else append("${trimNum(r.liters)} ל׳")
                append(if (r.full) " · מלא" else " · חלקי")
                if (r.totalOrDerived > 0)
                    append(" · ${"%.2f".format(r.totalOrDerived)} ₪" +
                        " (${"%.2f".format(r.pricePerLiterOrDerived)} ₪/ל׳)")
                val segKm = refs.getOrNull(i + 1)?.let {
                    RefuelLogic.segmentKm(r.odometerKm, it.odometerKm)
                }
                if (segKm != null) append(" · ${"%.0f".format(segKm)} ק״מ מהקודם")
                if (r.full) RefuelLogic.fullToFullConsumption(refs.drop(i))?.let {
                    append(" · צריכה ${"%.1f".format(it)} ל׳/100ק״מ")
                }
            }
        }
        val header = tv(if (refs.isEmpty())
            "עדיין אין. תדלוק יזוהה אוטומטית או בהזנה ידנית.\n\n" +
                RefuelManager.calibrationText(this)
            else "לחץ על תדלוק לתיקון או מחיקה.\n" +
                RefuelManager.calibrationText(this), 13f, textSub)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8)); addView(header)
        }
        lateinit var dialog: AlertDialog
        if (refs.isNotEmpty()) {
            val list = android.widget.ListView(this).apply {
                adapter = android.widget.ArrayAdapter(this@MainActivity,
                    android.R.layout.simple_list_item_1, lines)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(340))
                setOnItemClickListener { _, _, which, _ ->
                    dialog.dismiss(); editRefuelDialog(refs[which])
                }
            }
            box.addView(list)
        }
        dialog = AlertDialog.Builder(this).setTitle("היסטוריית תדלוקים")
            .setView(box)
            .setPositiveButton("סגור", null)
            .setNeutralButton("נסיעות אחרונות") { _, _ -> showSessions() }
            .create()
        dialog.show()
    }

    private fun showSessions() {
        val df = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("he"))
        val sessions = store.sessions()
        val body = if (sessions.isEmpty()) "עדיין אין נסיעות מתועדות."
            else sessions.joinToString("\n") {
                "• ${df.format(Date(it.startedAt))} — ${"%.1f".format(it.km)} ק״מ · ${"%.2f".format(it.fuelL)} ל׳"
            }
        textDialog("נסיעות אחרונות", body)
    }

    /** Settings split into sections with immediate save (v1.5),
     *  replacing the one huge profile dialog. All settings kept. */
    private fun profileDialog() {
        val sections = arrayOf("רכב", "מעקב והפעלה", "חניה", "Home Assistant", "מתקדם")
        AlertDialog.Builder(this).setTitle("הגדרות")
            .setItems(sections) { _, which ->
                when (which) {
                    0 -> vehicleSettings()
                    1 -> trackingSettings()
                    2 -> parkingSettings()
                    3 -> haSettings()
                    4 -> advancedSettings()
                }
            }.setNegativeButton("סגור", null).show()
    }

    private fun check(label: String, checked: Boolean, onChange: (Boolean) -> Unit) =
        CheckBox(this).apply {
            text = label; isChecked = checked; setTextColor(textMain)
            setOnCheckedChangeListener { _, v -> onChange(v); refresh() }
        }

    private fun vehicleSettings() {
        val name = input("שם הרכב", profile.vehicleName, numeric = false)
        val tank = input("נפח מיכל בליטרים (קונה דור 2: 47, דור 1: 50)",
            "%.0f".format(profile.tankLiters))
        val sensorFull = input(
            "קריאת חיישן במלא, בליטר (קונה: 47.2 במיכל 50; מתעדכן לבד מתדלוק מלא)",
            "%.1f".format(Locale.US, profile.sensorFullLiters))
        val odoBase = input("קילומטראז׳ בסיס ידני (ריק = אין; רק אם הרכב לא חושף)",
            if (profile.odometerBaselineKm > 0) "%.0f".format(profile.odometerBaselineKm) else "")
        val diesel = check("דיזל (אחרת בנזין)", profile.fuelType == "diesel") {
            profile.fuelType = if (it) "diesel" else "petrol"
        }
        AlertDialog.Builder(this).setTitle("הגדרות רכב")
            .setView(dialogScroll(listOf(name.first, name.second, tank.first, tank.second,
                sensorFull.first, sensorFull.second,
                odoBase.first, odoBase.second, diesel)))
            .setPositiveButton("שמור") { _, _ ->
                profile.vehicleName = name.second.text.toString().ifBlank { profile.vehicleName }
                tank.second.text.toString().toDoubleOrNull()?.let {
                    if (it in 10.0..150.0) profile.tankLiters = it
                    else Toast.makeText(this, "נפח מיכל לא סביר — לא נשמר", Toast.LENGTH_LONG).show()
                }
                sensorFull.second.text.toString().toDoubleOrNull()?.let {
                    if (it in 5.0..200.0) profile.sensorFullLiters = it
                    else Toast.makeText(this, "קריאת חיישן במלא לא סבירה — לא נשמרה",
                        Toast.LENGTH_LONG).show()
                }
                val base = odoBase.second.text.toString().toDoubleOrNull() ?: -1.0
                if (base != profile.odometerBaselineKm) {
                    profile.odometerBaselineKm = base
                    if (base > 0) {
                        profile.totalTrackedKm = 0.0
                        LiveState.odometerKm = base; LiveState.odometerSource = "בסיס ידני"
                    }
                }
                refresh()
            }.setNegativeButton("ביטול", null).show()
    }

    private fun trackingSettings() {
        val autoStartWas = profile.autoStartOnBt
        val views = mutableListOf<View>(
            check("התחל אוטומטית כשהמתאם מתחבר ב־Bluetooth", profile.autoStartOnBt) {
                profile.autoStartOnBt = it
                if (it && !autoStartWas) maybePromptBatteryExemption()
            },
            check("התחל מעקב גם בפתיחה רגילה של האפליקציה", profile.startOnOpen) {
                profile.startOnOpen = it
            },
            tv("כיבוי אוטומטי אחרי ניתוק Bluetooth", 13f, textSub, bold = true)
        )
        val choices = listOf(5, 10, 20, 30, 0)
        val labels = choices.map { if (it == 0) "לעולם לא" else "$it דקות" }
        val spinner = android.widget.Spinner(this).apply {
            adapter = android.widget.ArrayAdapter(this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item, labels)
            setSelection(choices.indexOf(profile.autoStopMinutes).coerceAtLeast(0))
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    profile.autoStopMinutes = choices[pos]
                }
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
        }
        views += spinner
        views += tv("מתאם נבחר: ${profile.adapterName.ifEmpty { "לא נבחר" }} (${profile.adapterTransport})",
            13f, textSub)
        views += button("בחר מתאם") { adapterPicker() }
        views += button("אפשר ריצה ברקע בלי הגבלת סוללה") { requestBatteryExemption() }
        views += tv(autoStartDiagText(), 12.5f, textSub)
        AlertDialog.Builder(this).setTitle("מעקב והפעלה")
            .setView(dialogScroll(views))
            .setPositiveButton("סגור", null).show()
    }

    private fun parkingSettings() {
        val ps = ParkingStore(this)
        val permText = if (ParkingManager.hasLocationPermission(this))
            "הרשאת מיקום: מאושרת" else "הרשאת מיקום: לא מאושרת — חניה תישמר בלי מיקום"
        AlertDialog.Builder(this).setTitle("הגדרות חניה")
            .setView(dialogScroll(listOf(
                check("שמור מיקום חניה אוטומטית בניתוק מהרכב", ps.autoEnabled) {
                    ps.autoEnabled = it
                },
                tv(permText, 13f, textSub),
                tv("מיקום נלקח רק ברגע החניה ונשמר רק בטלפון.", 12.5f, textSub)
            )))
            .setPositiveButton("סגור", null).show()
    }

    private fun advancedSettings() {
        val status = tv(RefuelManager.calibrationText(this), 12.5f, textSub)
        AlertDialog.Builder(this).setTitle("מתקדם")
            .setView(dialogScroll(listOf(
                check("נתוני לוח שעונים יונדאי/קיה (דלק בליטרים + קילומטראז׳)",
                    profile.hyundaiCluster) { profile.hyundaiCluster = it },
                check("לוג מורחב (TX/RX מלא בכל מחזור — לאבחון עמוק בלבד)",
                    profile.verboseLog) {
                    profile.verboseLog = it
                    AppLog.verbose = it
                    LiveState.addLog("Verbose log ${if (it) "on" else "off"}")
                },
                tv("במצב רגיל הלוג קצר: אירועים וסיכום פעם בדקה. " +
                    "לוג מורחב גדל מהר — הדלק רק כשמבקשים לוג מפורט, " +
                    "וכבה אחרי השיתוף.", 12.5f, textSub),
                status,
                button("כייל מהתדלוקים האחרונים") {
                    val n = RefuelManager.recalibrate(this, force = true)
                    status.text = RefuelManager.calibrationText(this)
                    Toast.makeText(this, if (n > 0)
                        "כויל מ־$n תדלוקים מאושרים אחרונים"
                        else "אין עדיין תדלוק מאושר עם ליטרים מהמשאבה",
                        Toast.LENGTH_LONG).show()
                },
                button("איפוס כיול תדלוק (בלי מחיקת היסטוריה)") {
                    AlertDialog.Builder(this).setTitle("לאפס כיול תדלוק?")
                        .setMessage("מקדם הערכת הליטרים יחזור ל־1.00. היסטוריית התדלוקים נשארת, ואפשר לכייל שוב מהתדלוקים האחרונים.")
                        .setPositiveButton("אפס") { _, _ ->
                            RefuelStore(this).resetCalibration()
                            status.text = RefuelManager.calibrationText(this)
                            Toast.makeText(this, "הכיול אופס", Toast.LENGTH_SHORT).show()
                        }.setNegativeButton("ביטול", null).show()
                },
                tv("גרסה " + (try {
                    val pi = packageManager.getPackageInfo(packageName, 0)
                    "${pi.versionName} (${pi.longVersionCode})"
                } catch (_: Exception) { "?" }), 13f, textSub)
            )))
            .setPositiveButton("סגור", null).show()
    }

    private fun haSettings() {
        val ha = HaStore(this)
        val haEnabled = check("שלח את כמות הדלק ל־Home Assistant (webhook)", ha.enabled) {
            if (it && !ha.hasUrl) {
                Toast.makeText(this, "הדבק קודם כתובת webhook", Toast.LENGTH_LONG).show()
                ha.enabled = false
            } else ha.enabled = it
        }
        val haUrl = input(
            if (ha.hasUrl) "כתובת webhook שמורה ומוצפנת — הדבק חדשה כדי להחליף, או השאר ריק"
            else "כתובת webhook של Home Assistant (HTTPS, למשל מ־Nabu Casa)",
            "", numeric = false)
        haUrl.second.hint = "https://hooks.nabu.casa/…"
        haUrl.second.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        val haStatus = tv(haStatusText(ha), 12.5f, textSub)
        fun savePastedUrl(): Boolean {
            val pasted = haUrl.second.text.toString().trim()
            if (pasted.isEmpty()) return true
            val err = HaLogic.validateUrl(pasted)
            if (err != null) { Toast.makeText(this, err, Toast.LENGTH_LONG).show(); return false }
            if (!ha.setWebhookUrl(pasted)) {
                Toast.makeText(this, "שמירת הכתובת נכשלה", Toast.LENGTH_LONG).show(); return false
            }
            haUrl.second.setText("")
            return true
        }
        val haTestBtn = button("שלח ערך בדיקה") {
            if (!savePastedUrl()) return@button
            val disp = UiLogic.displayFuel(
                LiveState.fuelLiters ?: profile.lastFuelLiters.takeIf { it >= 0 },
                profile.tankLiters, profile.sensorFullLiters)
            val liters = disp?.liters
            val pct = disp?.pct
            val odo = LiveState.odometerKm ?: profile.lastOdometerKm.takeIf { it > 0 }
            haStatus.text = "שולח בדיקה…"
            HaSender.sendTest(this, liters, pct, odo) { _, msg ->
                handler.post {
                    haStatus.text = haStatusText(ha)
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
        val haClearBtn = button("מחק כתובת webhook שמורה") {
            ha.clearWebhookUrl(); ha.enabled = false; haEnabled.isChecked = false
            haStatus.text = haStatusText(ha)
            Toast.makeText(this, "הכתובת נמחקה", Toast.LENGTH_SHORT).show()
        }
        AlertDialog.Builder(this).setTitle("Home Assistant — חיישן דלק")
            .setView(dialogScroll(listOf(haEnabled, haUrl.first, haUrl.second,
                haStatus, haTestBtn, haClearBtn)))
            .setPositiveButton("שמור") { _, _ -> savePastedUrl() }
            .setNegativeButton("ביטול", null).show()
    }

    private fun haStatusText(ha: HaStore): String {
        val urlState = if (ha.hasUrl) "כתובת שמורה (מוצפנת)" else "אין כתובת שמורה"
        val last = if (ha.lastAttemptAtMs > 0)
            "שליחה אחרונה: ${fmtTime(ha.lastAttemptAtMs)} — ${ha.lastResult}" else "עדיין לא נשלח"
        val pending = if (ha.pendingPayload != null) " · יש ערך ממתין לרשת" else ""
        return "$urlState · $last$pending"
    }

    private fun showDiagnostics() {
        val s = LiveState
        val pids = s.supportedPids.sorted().joinToString(" ") { "%02X".format(it) }
        val body = buildString {
            append("חיבור\n  מצב: ${s.status}\n")
            append("  מתאם: ${profile.adapterName} (${profile.adapterTransport})\n")
            append("  מקור קילומטראז׳: ${s.odometerSource.ifEmpty { "עדיין אין" }}\n\nהפעלה ועצירה\n")
            append(autoStartDiagText() + "\n")
            val ha = HaStore(this@MainActivity)
            append("\nHome Assistant\n  ${if (ha.enabled) "מופעל" else "כבוי"} · ${haStatusText(ha)}\n\nנתונים נתמכים\n")
            append("PIDs נתמכים (${s.supportedPids.size}):\n${pids.ifEmpty { "עדיין לא נסרק — התחבר לרכב" }}\n\n")
            append("מפתח: 2F דלק · A6 קילומטראז׳ · 5E קצב דלק · 10 MAF · 0D מהירות · 31 מרחק מאז מחיקת קודים\n\n")
            val logBody = AppLog.fullText()
            val logLines = if (logBody.isEmpty()) 0 else logBody.count { it == '\n' } + 1
            append("לוג ${if (profile.verboseLog) "מורחב" else "סיכום קצר"}: " +
                "כ־${AppLog.sizeBytes() / 1024} KB · $logLines שורות לשיתוף\n")
            append("לוג מתמשך (שורד סגירה/קריסה, בלי MAC ובלי כתובת webhook):\n")
            append(AppLog.tail(4000).ifEmpty { s.logText().takeLast(4000).ifEmpty { "(ריק)" } })
        }
        textDialog("אבחון", body, "שתף לוג" to { shareDiagnosticsLog(pids) })
    }

    /**
     * Share the diagnostics log as a FILE (v1.6.3). The old EXTRA_TEXT
     * share put up to ~512 KB into an Intent extra: past the Binder
     * transaction limit the chooser silently failed / crashed, which
     * is exactly when the log is needed. File via FileProvider with a
     * ClipData grant (chooser propagates it), then bounded-text and
     * clipboard fallbacks with a clear message — never silent nothing.
     * Content is re-sanitized: no MAC, URL or VIN leaves the phone.
     */
    private fun shareDiagnosticsLog(pids: String) {
        val body = AppLog.fullText().ifEmpty { LiveState.logText() }
        val pi = try { packageManager.getPackageInfo(packageName, 0) } catch (_: Exception) { null }
        val header = LogSummary.header(
            versionName = pi?.versionName ?: "?",
            versionCode = pi?.longVersionCode ?: 0L,
            dateText = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date()),
            adapterLabel = listOf(profile.adapterName, "(${profile.adapterTransport})")
                .filter { it.isNotBlank() }.joinToString(" "),
            pids = pids,
            autoStartDiag = autoStartDiagText(),
            verbose = profile.verboseLog,
            bodyBytes = body.toByteArray(Charsets.UTF_8).size,
            bodyLines = if (body.isEmpty()) 0 else body.count { it == '\n' } + 1
        )
        val text = AppLog.sanitize(header + "\n\n" + body)
        if (text.isBlank()) {
            Toast.makeText(this, "הלוג ריק עדיין", Toast.LENGTH_LONG).show(); return
        }
        try {
            val dir = java.io.File(cacheDir, "shared").apply { mkdirs() }
            val f = java.io.File(dir, "obd-log.txt")
            f.writeText(text)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "OBD log ${profile.vehicleName}")
                clipData = ClipData.newUri(contentResolver, f.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "שיתוף לוג").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
            return
        } catch (e: Exception) {
            AppLog.log("Log file share failed: ${e.javaClass.simpleName}: ${e.message}")
        }
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "OBD log ${profile.vehicleName}")
                putExtra(Intent.EXTRA_TEXT, text.takeLast(30_000))
            }
            startActivity(Intent.createChooser(send, "שיתוף לוג"))
            return
        } catch (e: Exception) {
            AppLog.log("Log text share failed: ${e.javaClass.simpleName}: ${e.message}")
        }
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("OBD log", text.takeLast(100_000)))
            Toast.makeText(this, "השיתוף נכשל — הלוג הועתק, אפשר להדביק אותו בצ׳אט",
                Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            Toast.makeText(this, "שיתוף הלוג נכשל", Toast.LENGTH_LONG).show()
        }
    }

    private fun showTaskerHelp() {
        val body = """
            הפעלה מהירה עם Tasker (הדרך האמינה):
            1. ב־Tasker צור Profile לפי חיבור Bluetooth לרכב/למתאם, או לפי מיקום/שעה.
            2. הוסף Action: ‏System ← Send Intent.
            3. מלא: ‏Action = com.roman.obdcompanion.START_BACKGROUND
               ‏Target = Activity
               ‏Package = com.roman.obdcompanion
               ‏Class = com.roman.obdcompanion.TrampolineActivity
            4. לעצירה: אותו דבר עם Action = com.roman.obdcompanion.STOP_BACKGROUND

            חלופה — שידור (Broadcast):
            Send Intent עם Action = com.roman.obdcompanion.action.START ו־Target = Broadcast Receiver. שים לב: ב־Android 12 ומעלה המערכת עלולה לחסום הפעלת שירות רקע משידור, לכן שיטת ה־Activity למעלה עדיפה.

            קיצורי דרך: לחיצה ארוכה על אייקון האפליקציה מציגה "התחל מעקב" ו"עצור מעקב" — אפשר גם לגרור למסך הבית.

            כיבוי אוטומטי: כשה־Bluetooth מתנתק (יצאת מהרכב), מתחילה ספירה לאחור של ${profile.autoStopMinutes} דקות (ניתן לשינוי בפרופיל, 0 = לעולם לא). חיבור מחדש מבטל. בסיום השירות נסגר לבד והנסיעה נשמרת.

            הפעלה עם Automate (LlamaLab):
            1. צור Flow עם טריגר חיבור Bluetooth לרכב או למתאם ה־OBD.
            2. הוסף בלוק App start ומלא:
               ‏Package = com.roman.obdcompanion
               ‏Activity class = com.roman.obdcompanion.TrampolineActivity
               ‏Action = "com.roman.obdcompanion.START_BACKGROUND"
               (בשדה במצב fx ‏Action נכתב עם מירכאות, כמו למעלה.)
            3. שאר השדות (Data URI, MIME type, Category, Extras, Flags) נשארים ריקים.
            ה־Activity שקופה: היא מפעילה את שירות המעקב ונסגרת בלי לפתוח מסך. השירות מתחבר למתאם השמור ומנסה שוב אם המתאם עוד לא נדלק. עדיף App start על Broadcast send, כי Android 12+ עלול לחסום הפעלת שירות רקע משידור.

            הפעלה אוטומטית בלי Tasker/Automate: מופעלת כברירת מחדל אחרי בחירת מתאם (אפשר לכבות בפרופיל). כשהמתאם מתחבר ב־Bluetooth המעקב מתחיל לבד, אבל Android עלול להגביל הפעלה מהרקע — מומלץ לאשר ריצה בלי הגבלת סוללה (כפתור בפרופיל) ולפתוח את האפליקציה לפחות פעם אחת אחרי התקנה. במסך הראשי ובפרופיל מוצג אבחון: אירוע חיבור אחרון, ניסיון הפעלה אחרון והתוצאה שלו.

            Home Assistant: בפרופיל אפשר להדביק כתובת webhook (למשל מ־Nabu Casa) ולהפעיל שליחת דלק. האפליקציה שולחת ליטרים, אחוז וקילומטראז׳ כשהמפלס יציב בעמידה ובסיום נסיעה, ושומרת ערך אחרון לשליחה כשחוזרת רשת. הכתובת נשמרת מוצפנת ולא מופיעה בלוג.
        """.trimIndent()
        textDialog("Tasker, Automate והפעלה אוטומטית", body)
    }

    private fun requestBatteryExemption() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")))
            } else Toast.makeText(this, "האפליקציה כבר פטורה מהגבלת סוללה", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "לא ניתן לפתוח את ההגדרה", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestPermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
                needed += Manifest.permission.BLUETOOTH_CONNECT
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED)
                needed += Manifest.permission.BLUETOOTH_SCAN
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
                needed += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            needed += Manifest.permission.POST_NOTIFICATIONS
        if (needed.isNotEmpty()) ActivityCompat.requestPermissions(this, needed.toTypedArray(), 1)
    }
}

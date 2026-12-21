package com.roman.obdcompanion

import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * PID Explorer: read-only scanning, console, live watch, guided differential
 * experiments, custom sensors and logging.
 *
 * Connection ownership: if the tracking service is connected, the explorer
 * borrows its ELM channel and pauses dashboard polling (ObdService.explorerHold)
 * so two pollers never fight. Otherwise it opens its own connection to the
 * profile adapter, or runs against the demo simulator.
 */
class ExplorerActivity : AppCompatActivity() {
    private lateinit var profile: Profile
    private lateinit var store: Store
    private val handler = Handler(Looper.getMainLooper())
    private val night get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val bg get() = if (night) Color.parseColor("#10181A") else Color.parseColor("#F2F6F6")
    private val cardBg get() = if (night) Color.parseColor("#1B2629") else Color.WHITE
    private val textMain get() = if (night) Color.parseColor("#E8F0F0") else Color.parseColor("#14323A")
    private val textSub get() = if (night) Color.parseColor("#B4CCCF") else Color.parseColor("#47636A")
    private val teal = Color.parseColor("#0E6E6E")
    /** Accent text, WCAG AA in both modes (see MainActivity). */
    private val accent get() = if (night) Color.parseColor("#5EEAD4") else Color.parseColor("#0A5C5C")
    private val amber = Color.parseColor("#E8A33D")
    private val red = Color.parseColor("#C0392B")

    // ---- session ----
    private enum class Mode { NONE, SERVICE, OWN, DEMO }
    @Volatile private var mode = Mode.NONE
    private var ownTransport: Transport? = null
    private var ownElm: Elm? = null
    @Volatile private var currentHeader = "7DF"
    private val queryLock = Object()
    // Generation per background activity: stop+start must not leave the
    // old thread alive next to the new one (shared boolean was not enough).
    @Volatile private var sessionGen = 0
    @Volatile private var connecting = false

    private lateinit var statusView: TextView
    private val panels = mutableMapOf<String, LinearLayout>()
    private val tabButtons = mutableMapOf<String, Button>()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, radius: Int = 14): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        profile = Profile(this); store = Store(this)
        ExplorerLog.init(this)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        loadWatch()
        buildUi()
        if (LiveState.demo && LiveState.serviceRunning) connect(demoWanted = true)
        else if (LiveState.serviceRunning && ObdService.activeElm != null) connect(demoWanted = false)
    }

    override fun onDestroy() {
        scanCancel = true
        stopWatch(); stopConsolePoll(); stopExperiment(save = false)
        disconnect()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---------- connection ----------
    private fun setStatus(s: String) { handler.post { if (::statusView.isInitialized) statusView.text = s } }

    private fun connect(demoWanted: Boolean) {
        if (mode != Mode.NONE || connecting) { toast("כבר מחובר — נתק קודם אם צריך"); return }
        connecting = true
        val gen = sessionGen
        setStatus("מתחבר…")
        Thread {
          try {
            when {
                demoWanted || (LiveState.demo && LiveState.serviceRunning) -> {
                    mode = Mode.DEMO; currentHeader = "7DF"
                    setStatus("מצב הדגמה — נתונים מדומים (כולל DID דלת מדומה לניסוי)")
                }
                LiveState.serviceRunning && ObdService.activeElm != null -> {
                    ObdService.explorerHold = true
                    mode = Mode.SERVICE; currentHeader = "7DF"
                    setStatus("מחובר דרך שירות המעקב — דגימת הלוח מושהית בזמן החיפוש")
                }
                LiveState.serviceRunning -> setStatus("שירות המעקב רץ אבל עדיין לא מחובר לרכב — המתן לחיבור, או עצור מעקב ונסה שוב, או הפעל הדגמה")
                profile.adapterMac.isEmpty() -> setStatus("לא נבחר מתאם — בחר מתאם במסך הראשי, או הפעל הדגמה")
                else -> {
                    val t: Transport = if (profile.adapterTransport == "ble") BleTransport(this) else ClassicTransport(this)
                    val elm = Elm(t)
                    val ok = try { t.connect(profile.adapterMac, elm) } catch (e: Exception) { false }
                    if (ok && elm.init()) {
                        ownTransport = t; ownElm = elm; mode = Mode.OWN; currentHeader = "7DF"
                        setStatus("מחובר למתאם ${profile.adapterName} (חיבור עצמאי של מסך החיפוש)")
                    } else {
                        try { t.close() } catch (_: Exception) {}
                        setStatus("החיבור נכשל — בדוק שהמתאם מחובר, סוויץ׳ דלוק, ואין אפליקציה אחרת שמחזיקה אותו")
                    }
                }
            }
            if (gen != sessionGen) {
                // Disconnected/destroyed while connecting: do not resurrect.
                if (mode == Mode.SERVICE) ObdService.explorerHold = false
                try { ownTransport?.close() } catch (_: Exception) {}
                ownTransport = null; ownElm = null; mode = Mode.NONE
            }
            handler.post { refreshLogPanel() }
          } finally { connecting = false }
        }.start()
    }

    private fun disconnect() {
        sessionGen++
        scanCancel = true
        stopWatch(); stopConsolePoll(); stopExperiment(save = false)
        val wasMode = mode
        val transport = ownTransport
        val elm = ownElm
        mode = Mode.NONE; ownTransport = null; ownElm = null
        setStatus("לא מחובר")
        if (wasMode == Mode.NONE) return
        // Restore adapter state (header 7DF + receive filter cleared)
        // BEFORE releasing the service hold / closing: leaving ATSH7C6 +
        // ATCRA7CE behind froze dashboard polling with NO DATA.
        Thread {
            synchronized(queryLock) {
                try {
                    when (wasMode) {
                        Mode.SERVICE -> ObdService.activeElm?.let { listOf("ATAR","ATSH7DF","ATE0","ATL0","ATS0","ATH0","ATAT1","ATSP0").forEach { c -> it.cmd(c, 2000) } }
                        Mode.OWN -> elm?.let { listOf("ATAR","ATSH7DF","ATE0","ATL0","ATS0","ATH0","ATAT1","ATSP0").forEach { c -> it.cmd(c, 2000) } }
                        Mode.DEMO -> { DemoElm.cmd("ATAR"); DemoElm.cmd("ATSH7DF") }
                        Mode.NONE -> {}
                    }
                } catch (_: Exception) {}
            }
            if (wasMode == Mode.SERVICE) ObdService.explorerHold = false
            try { transport?.close() } catch (_: Exception) {}
            currentHeader = "7DF"
        }.start()
    }

    private fun rawCmd(command: String, timeoutMs: Long): String = when (mode) {
        Mode.DEMO -> DemoElm.cmd(command, timeoutMs)
        Mode.SERVICE -> ObdService.activeElm?.cmd(command, timeoutMs) ?: ""
        Mode.OWN -> ownElm?.cmd(command, timeoutMs) ?: ""
        Mode.NONE -> ""
    }

    /** Synchronized, header-aware, safety-checked query. Call from worker threads. */
    private fun query(header: String, command: String, timeoutMs: Long = 3000): String {
        val cmd = command.uppercase().replace(" ", "")
        PidSafety.check(cmd)?.let { return "BLOCKED: $it" }
        PidSafety.checkHeader(header)?.let { return "BLOCKED: $it" }
        synchronized(queryLock) {
            val targetHeader = header.uppercase().ifEmpty { "7DF" }
            if (targetHeader != currentHeader) {
                rawCmd("ATSH$targetHeader", 2000)
                if (targetHeader == "7DF") rawCmd("ATAR", 2000)
                else targetHeader.toIntOrNull(16)?.let { rawCmd("ATCRA%03X".format(it + 8), 2000) }
                currentHeader = targetHeader
            }
            val resp = rawCmd(cmd, timeoutMs)
            // Keep currentHeader in sync with manual AT commands from the
            // console, or the next query skips a needed ATSH.
            when {
                cmd.startsWith("ATSH") && cmd.length == 7 -> currentHeader = cmd.substring(4)
                cmd == "ATAR" && currentHeader != "7DF" -> { /* filter cleared, header stays */ }
            }
            ExplorerLog.log("TX $targetHeader $cmd | RX ${resp.replace("\r", " ").replace("\n", " ").trim()}")
            return resp
        }
    }

    private fun requireConnected(): Boolean {
        if (mode == Mode.NONE) { toast("קודם התחבר לרכב או הפעל הדגמה"); return false }
        return true
    }

    // ---------- small UI helpers ----------
    private fun toast(s: String) { handler.post { Toast.makeText(this, s, Toast.LENGTH_LONG).show() } }
    private fun tv(text: String, size: Float = 14f, color: Int = textMain, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(0, dp(3), 0, dp(3))
        }
    private fun mono(text: String, size: Float = 13f): TextView = tv(text, size, textMain).apply {
        typeface = Typeface.MONOSPACE; layoutDirection = View.LAYOUT_DIRECTION_LTR; textAlignment = View.TEXT_ALIGNMENT_VIEW_START
    }
    private fun button(text: String, primary: Boolean = false, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text; isAllCaps = false; textSize = 14.5f; minHeight = dp(48)
            background = rounded(if (primary) teal else cardBg)
            setTextColor(if (primary) Color.WHITE else accent)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) }
        }
    private fun rowButton(text: String, primary: Boolean = false, onClick: () -> Unit): Button =
        button(text, primary, onClick).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { topMargin = dp(7); marginEnd = dp(5) }
        }
    private fun hrow(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { addView(it) }
    }
    private fun input(label: String, value: String = "", numeric: Boolean = false): Pair<TextView, EditText> {
        val edit = EditText(this).apply {
            setText(value); setTextColor(textMain); textSize = 15f
            if (numeric) inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        return tv(label, 13f, textSub, bold = true) to edit
    }
    private fun sectionBox(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(cardBg, 18)
        setPadding(dp(14), dp(12), dp(14), dp(14))
        elevation = dp(2).toFloat()
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(28)); setBackgroundColor(bg)
        }
        root.addView(tv("חיפוש PID", 26f, textMain, bold = true))
        root.addView(tv("מציאת נתונים ספציפיים ברכב: סריקה, מעקב חי וניסוי מודרך — קריאה בלבד", 13.5f, textSub))

        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = rounded(teal, 18)
            setPadding(dp(16), dp(13), dp(16), dp(13))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        statusView = tv("לא מחובר", 16f, Color.WHITE, bold = true)
        statusCard.addView(statusView)
        statusCard.addView(tv("⚠ בטיחות: רק כשהרכב חונה, סוויץ׳ דלוק. המסך הזה קורא בלבד — פקודות כתיבה/מחיקה חסומות.",
            12.5f, Color.parseColor("#CFE8E8")))
        root.addView(statusCard)
        root.addView(hrow(
            rowButton("התחבר לרכב", primary = true) { connect(demoWanted = false) },
            rowButton("הדגמה") { connect(demoWanted = true) },
            rowButton("נתק") { disconnect() }
        ))

        val tabs = listOf(
            "scan" to "סריקה", "console" to "קונסולה", "watch" to "מעקב חי",
            "wizard" to "ניסוי מודרך", "sensors" to "חיישנים שלי", "log" to "לוג"
        )
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((key, label) in tabs) {
            val b = Button(this).apply {
                text = label; isAllCaps = false; textSize = 14f; minHeight = dp(46)
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6); topMargin = dp(12) }
                setOnClickListener { showPanel(key) }
            }
            tabButtons[key] = b; tabRow.addView(b)
        }
        root.addView(HorizontalScrollView(this).apply { addView(tabRow); isHorizontalScrollBarEnabled = false })

        panels["scan"] = buildScanPanel()
        panels["console"] = buildConsolePanel()
        panels["watch"] = buildWatchPanel()
        panels["wizard"] = buildWizardPanel()
        panels["sensors"] = buildSensorsPanel()
        panels["log"] = buildLogPanel()
        panels.values.forEach { root.addView(it) }
        showPanel("scan")

        val scroll = ScrollView(this).apply { setBackgroundColor(bg); addView(root) }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
        setContentView(scroll)
    }

    private fun showPanel(key: String) {
        panels.forEach { (k, v) -> v.visibility = if (k == key) View.VISIBLE else View.GONE }
        tabButtons.forEach { (k, b) ->
            b.background = rounded(if (k == key) teal else cardBg)
            b.setTextColor(if (k == key) Color.WHITE else accent)
        }
        if (key == "sensors") refreshSensors()
        if (key == "log") refreshLogPanel()
        if (key == "watch") renderWatchRows()
    }

    // ================= SCAN =================
    private lateinit var scanStatus: TextView
    private lateinit var scanResultsView: TextView
    private lateinit var didHeaderInput: EditText
    private lateinit var didStartInput: EditText
    private lateinit var didEndInput: EditText
    private lateinit var moduleCustomInput: EditText
    @Volatile private var scanCancel = false
    @Volatile private var scanning = false

    private fun buildScanPanel(): LinearLayout {
        val box = sectionBox()
        box.addView(tv("סריקת מודולים ונתונים", 17f, textMain, bold = true))
        box.addView(tv("כל הסריקות קריאה בלבד וניתנות לביטול. סריקת DID של 256 כתובות לוקחת בדרך כלל דקה־שתיים.", 13f, textSub))
        scanStatus = tv("", 14f, accent, bold = true)
        box.addView(scanStatus)

        box.addView(button("1) סרוק PIDs תקניים נתמכים (Mode 01)") { scanStandard() })
        box.addView(button("2) גלה מודולים ברכב (TesterPresent)") { probeModules() })
        val mc = input("כתובת מודול נוספת לבדיקה (Hex, למשל 7A0)", "")
        moduleCustomInput = mc.second
        box.addView(mc.first); box.addView(mc.second)

        box.addView(tv("3) סריקת DID במודול (שירות 22)", 15f, textMain, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) }
        })
        val dh = input("כתובת מודול (לוח שעונים 7C6 · מנוע 7E0 · גוף 770)", "7C6")
        didHeaderInput = dh.second; box.addView(dh.first); box.addView(dh.second)
        val ds = input("מ־DID (Hex)", "B000"); didStartInput = ds.second
        val de = input("עד DID (Hex)", "B0FF"); didEndInput = de.second
        box.addView(hrow(
            LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                addView(ds.first); addView(ds.second) },
            LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                addView(de.first); addView(de.second) }
        ))
        box.addView(hrow(
            rowButton("B000–B0FF\nלוח/גוף") { didStartInput.setText("B000"); didEndInput.setText("B0FF") },
            rowButton("C000–C0FF") { didStartInput.setText("C000"); didEndInput.setText("C0FF") },
            rowButton("E000–E0FF\nמנוע") { didStartInput.setText("E000"); didEndInput.setText("E0FF") },
            rowButton("F180–F1FF\nזיהוי") { didStartInput.setText("F180"); didEndInput.setText("F1FF") }
        ))
        box.addView(hrow(
            rowButton("התחל סריקת DID", primary = true) { scanDids() },
            rowButton("בטל סריקה") { scanCancel = true }
        ))
        box.addView(hrow(
            rowButton("הצג תוצאות שמורות") { showStoredScan() },
            rowButton("הוסף חיוביים למעקב") { addScanPositivesToWatch() }
        ))
        box.addView(hrow(
            rowButton("ייצא תוצאות CSV") { exportScan() },
            rowButton("נקה תוצאות שמורות") {
                store.clearScanResults(); scanResultsView.text = ""; toast("התוצאות נמחקו")
            }
        ))
        scanResultsView = mono("")
        box.addView(scanResultsView)
        return box
    }

    private fun scanStandard() {
        if (!requireConnected() || scanning) return
        scanning = true; scanCancel = false
        scanStatus.text = "סורק PIDs תקניים…"
        Thread {
            try {
                val supported = sortedSetOf<Int>()
                var base = 0x00
                while (base <= 0xA0 && !scanCancel) {
                    val resp = query("", "01%02X".format(base), 5000)
                    // Union every ECU bitmap (same fix as Elm.discoverPids).
                    val pids = Elm.bitmapPids(base, resp)
                    if (pids.isEmpty()) break
                    supported += pids
                    if (!supported.contains(base + 0x20)) break
                    base += 0x20
                }
                if (supported.isNotEmpty()) LiveState.supportedPids = supported
                val text = buildString {
                    append("נמצאו ${supported.size} PIDs נתמכים:\n")
                    for (pid in supported) append("%02X  %s\n".format(pid, PidUtil.pidNames[pid] ?: ""))
                }
                handler.post {
                    scanStatus.text = "סריקת PIDs תקניים הסתיימה — ${supported.size} נתמכים"
                    scanResultsView.text = text
                }
            } finally { scanning = false }
        }.start()
    }

    private fun probeModules() {
        if (!requireConnected() || scanning) return
        scanning = true; scanCancel = false
        scanStatus.text = "מגלה מודולים…"
        val custom = moduleCustomInput.text.toString().trim().uppercase()
        Thread {
          try {
            val headers = PidUtil.modulePresets.map { it.first }.toMutableList()
            if (custom.matches(Regex("[0-9A-F]{3}")) && custom !in headers) headers += custom
            val rows = mutableListOf<ScanRow>()
            val sb = StringBuilder()
            for ((idx, header) in headers.withIndex()) {
                if (scanCancel) break
                val label = PidUtil.modulePresets.firstOrNull { it.first == header }?.second ?: "מותאם אישית"
                val resp = query(header, "3E00", 1800)
                val (cls, clsLabel) = PidUtil.classify("3E00", resp)
                val answered = cls == "POSITIVE"
                sb.append("${if (answered) "✓" else "·"} $header $label — ${if (answered) "עונה" else clsLabel}\n")
                rows += ScanRow(0, System.currentTimeMillis(), header, "3E00", cls, label, PidUtil.hexCompact(Elm.hexBytes(resp)))
                handler.post { scanStatus.text = "מגלה מודולים… ${idx + 1}/${headers.size}"; scanResultsView.text = sb.toString() }
                Thread.sleep(60)
            }
            store.saveScanResults(rows)
            handler.post {
                scanStatus.text = if (scanCancel) "הגילוי בוטל" else "גילוי מודולים הסתיים — התוצאות נשמרו"
                scanResultsView.text = sb.toString() +
                    "\nמודול שעונה הוא מועמד לסריקת DID. דלתות ונעילה בדרך כלל ב־BCM/לוח שעונים."
            }
          } finally { scanning = false }
        }.start()
    }

    private fun scanDids() {
        if (!requireConnected() || scanning) return
        val header = didHeaderInput.text.toString().trim().uppercase()
        val start = didStartInput.text.toString().trim().toIntOrNull(16)
        val end = didEndInput.text.toString().trim().toIntOrNull(16)
        if (!header.matches(Regex("[0-9A-F]{3}")) || start == null || end == null || end < start || end - start > 4095) {
            toast("בדוק כתובת מודול וטווח DID (עד 4096 כתובות)"); return
        }
        scanning = true; scanCancel = false
        val total = end - start + 1
        scanStatus.text = "סורק DID במודול $header…"
        Thread {
          try {
            val rows = mutableListOf<ScanRow>()
            var positives = 0; var interesting = 0
            val sb = StringBuilder()
            for ((idx, did) in (start..end).withIndex()) {
                if (scanCancel) break
                val cmd = "22%04X".format(did)
                var resp = query(header, cmd, 1500)
                var (cls, label) = PidUtil.classify(cmd, resp)
                if (cls == "NRC78") { Thread.sleep(350); resp = query(header, cmd, 2000); val r = PidUtil.classify(cmd, resp); cls = r.first; label = r.second }
                val payload = PidUtil.payload(cmd, resp)
                rows += ScanRow(0, System.currentTimeMillis(), header, cmd, cls, label,
                    payload?.let { PidUtil.hexCompact(it) } ?: PidUtil.hexCompact(Elm.hexBytes(resp)))
                if (cls == "POSITIVE") {
                    positives++
                    sb.append("✓ $header $cmd  ${payload?.let { PidUtil.hex(it) } ?: ""}\n")
                } else if (cls == "NRC33" || cls == "NRC22") {
                    interesting++
                    sb.append("◐ $header $cmd  $label\n")
                }
                if (idx % 8 == 0 || cls == "POSITIVE") handler.post {
                    scanStatus.text = "סורק $header… ${idx + 1}/$total · נמצאו $positives"
                    scanResultsView.text = sb.toString()
                }
                Thread.sleep(25)
            }
            store.saveScanResults(rows)
            handler.post {
                scanStatus.text = (if (scanCancel) "הסריקה בוטלה" else "הסריקה הסתיימה") +
                    " — $positives ענו, $interesting מעניינים (קיימים אך חסומים/מותנים). הכל נשמר."
                scanResultsView.text = sb.toString().ifEmpty { "אף DID בטווח לא ענה. נסה מודול או טווח אחר." }
            }
          } finally { scanning = false }
        }.start()
    }

    private fun showStoredScan() {
        scanResultsView.text = "טוען…"
        Thread {
            val rows = store.scanResults()
            val text = if (rows.isEmpty()) "אין תוצאות שמורות עדיין." else {
                val positives = rows.filter { it.classification == "POSITIVE" }
                buildString {
                    append("שמורות: ${rows.size} תוצאות, ${positives.size} חיוביות\n\n")
                    for (r in positives.take(300))
                        append("✓ ${r.header} ${r.command}  ${r.responseHex}  ${r.label}\n")
                    val interesting = rows.filter { it.classification == "NRC33" || it.classification == "NRC22" }
                    if (interesting.isNotEmpty()) {
                        append("\nקיימים אך חסומים/מותנים:\n")
                        for (r in interesting.take(100)) append("◐ ${r.header} ${r.command}  ${r.label}\n")
                    }
                }
            }
            handler.post { scanResultsView.text = text }
        }.start()
    }

    private fun addScanPositivesToWatch() {
        val positives = store.scanResults(onlyPositive = true)
            .filter { it.command.startsWith("22") }
            .distinctBy { it.header + it.command }.take(40)
        if (positives.isEmpty()) { toast("אין תוצאות חיוביות שמורות — הרץ סריקת DID קודם"); return }
        var added = 0
        for (r in positives) if (addToWatch(Candidate(r.header, r.command, "מסריקה"), save = false)) added++
        saveWatch(); renderWatchRows()
        toast("נוספו $added מועמדים למעקב חי")
        showPanel("watch")
    }

    private fun exportScan() {
        Thread {
            val rows = store.scanResults(limit = 10000)
            if (rows.isEmpty()) { toast("אין תוצאות לייצוא"); return@Thread }
            fun csv(v: String) = "\"" + v.replace("\"", "\"\"") + "\""
            val csvText = buildString {
                append("timestamp_ms,header,command,classification,label,response_hex\n")
                for (r in rows) append("${r.at},${csv(r.header)},${csv(r.command)},${csv(r.classification)},${csv(r.label)},${csv(r.responseHex)}\n")
            }
            handler.post { shareTextFile("obd-scan-${stamp()}.csv", csvText, "text/csv") }
        }.start()
    }

    // ================= CONSOLE =================
    private lateinit var consoleHeader: EditText
    private lateinit var consoleCommand: EditText
    private lateinit var consoleFormula: EditText
    private lateinit var consoleInterval: EditText
    private lateinit var consoleResult: TextView
    private lateinit var consoleHistoryView: LinearLayout
    @Volatile private var consolePolling = false
    @Volatile private var consoleGen = 0
    private val consoleHistory = mutableListOf<Candidate>()

    private fun buildConsolePanel(): LinearLayout {
        val box = sectionBox()
        box.addView(tv("קונסולת שאילתה ידנית", 17f, textMain, bold = true))
        box.addView(tv("קריאה בלבד: שירותים 01/02/03/07/09/0A/22/3E. נוסחה על בייטי התשובה: A הוא הראשון, למשל A*100/255 או (A>>2)&1.",
            13f, textSub))
        val h = input("כתובת מודול (ריק = 7DF תקני, לוח שעונים 7C6)", "")
        consoleHeader = h.second; box.addView(h.first); box.addView(h.second)
        val c = input("פקודה Hex (למשל 012F או 22B002)", "012F")
        consoleCommand = c.second; box.addView(c.first); box.addView(c.second)
        val f = input("נוסחה (אופציונלי)", "A*100/255")
        consoleFormula = f.second; box.addView(f.first); box.addView(f.second)
        val iv = input("מרווח דגימה חוזרת (מילישניות)", "1000", numeric = true)
        consoleInterval = iv.second; box.addView(iv.first); box.addView(iv.second)
        box.addView(hrow(
            rowButton("שלח", primary = true) { sendConsoleOnce() },
            rowButton("דגימה חוזרת") { toggleConsolePoll() }
        ))
        box.addView(hrow(
            rowButton("הוסף למעקב חי") {
                if (addToWatch(currentConsoleCandidate())) { toast("נוסף למעקב"); showPanel("watch") }
            },
            rowButton("שמור כחיישן שלי") { prefillSensor(currentConsoleCandidate()) }
        ))
        consoleResult = mono("")
        box.addView(consoleResult)
        box.addView(tv("מועמדים מוכנים לקונה (חלקם לא מאומתים — זה בדיוק מה שבודקים):", 14f, textMain, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        })
        for (preset in PidUtil.presets) {
            box.addView(button("${preset.label}\n${preset.header.ifEmpty { "7DF" }} ${preset.command}") {
                consoleHeader.setText(preset.header)
                consoleCommand.setText(preset.command)
                consoleFormula.setText(preset.formula)
                sendConsoleOnce()
            })
        }
        box.addView(tv("היסטוריה:", 14f, textMain, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        })
        consoleHistoryView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(consoleHistoryView)
        return box
    }

    private fun currentConsoleCandidate(): Candidate = Candidate(
        header = consoleHeader.text.toString().trim().uppercase(),
        command = consoleCommand.text.toString().trim().uppercase().replace(" ", ""),
        formula = consoleFormula.text.toString().trim()
    )

    private fun sendConsoleOnce() {
        if (!requireConnected()) return
        val cand = currentConsoleCandidate()
        PidSafety.check(cand.command)?.let { consoleResult.text = "⛔ $it"; return }
        PidSafety.checkHeader(cand.header)?.let { consoleResult.text = "⛔ $it"; return }
        consoleResult.text = "שולח…"
        Thread {
            val resp = query(cand.header, cand.command, 4000)
            val payload = PidUtil.payload(cand.command, resp)
            val (cls, label) = PidUtil.classify(cand.command, resp)
            val value = payload?.let { Formula.eval(cand.formula, it) }
            val text = buildString {
                append("${cand.header.ifEmpty { "7DF" }} ${cand.command}  →  $label\n")
                append("גולמי: ${resp.replace("\r", " ").replace("\n", " ").trim()}\n")
                if (payload != null) {
                    append("בייטים: ${PidUtil.hex(payload)}\n")
                    payload.forEachIndexed { i, b ->
                        append("${'A' + i}=$b (0x%02X)  ".format(b))
                        if (i % 4 == 3) append("\n")
                    }
                    append("\n")
                }
                if (value != null) append("ערך לפי נוסחה: ${"%.3f".format(value)}\n")
            }
            handler.post {
                consoleResult.text = text
                if (consoleHistory.firstOrNull()?.id != cand.id) {
                    consoleHistory.add(0, cand)
                    if (consoleHistory.size > 15) consoleHistory.removeAt(consoleHistory.lastIndex)
                    renderConsoleHistory()
                }
            }
        }.start()
    }

    private fun renderConsoleHistory() {
        consoleHistoryView.removeAllViews()
        for (cand in consoleHistory) {
            consoleHistoryView.addView(button("${cand.header.ifEmpty { "7DF" }} ${cand.command}  ${cand.formula}") {
                consoleHeader.setText(cand.header); consoleCommand.setText(cand.command)
                consoleFormula.setText(cand.formula); sendConsoleOnce()
            })
        }
    }

    private fun toggleConsolePoll() {
        if (consolePolling) { stopConsolePoll(); toast("הדגימה החוזרת הופסקה"); return }
        if (!requireConnected()) return
        // Snapshot inputs on the UI thread; the worker never touches Views.
        val cand = currentConsoleCandidate()
        val interval = consoleInterval.text.toString().toLongOrNull()?.coerceIn(200, 10000) ?: 1000
        PidSafety.check(cand.command)?.let { consoleResult.text = "⛔ $it"; return }
        PidSafety.checkHeader(cand.header)?.let { consoleResult.text = "⛔ $it"; return }
        consolePolling = true
        val gen = ++consoleGen
        toast("דוגם שוב ושוב — לחץ שוב לעצירה")
        Thread {
            try {
                while (consolePolling && gen == consoleGen && mode != Mode.NONE) {
                    val resp = query(cand.header, cand.command, 3000)
                    val payload = PidUtil.payload(cand.command, resp)
                    val value = payload?.let { Formula.eval(cand.formula, it) }
                    handler.post {
                        consoleResult.text = "${cand.header.ifEmpty { "7DF" }} ${cand.command}\n" +
                            "בייטים: ${payload?.let { PidUtil.hex(it) } ?: resp.trim()}\n" +
                            (value?.let { "ערך: ${"%.3f".format(java.util.Locale.US, it)}" } ?: "")
                    }
                    Thread.sleep(interval)
                }
            } finally { if (gen == consoleGen) consolePolling = false }
        }.start()
    }
    private fun stopConsolePoll() { consolePolling = false; consoleGen++ }

    // ================= WATCH =================
    private data class WatchItem(
        val candidate: Candidate,
        var lastBytes: List<Int>? = null,
        var prevBytes: List<Int>? = null,
        var minValue: Double? = null,
        var maxValue: Double? = null,
        var lastChangeMs: Long = 0,
        var rowView: TextView? = null
    )
    private val watchItems = mutableListOf<WatchItem>()
    private lateinit var watchListView: LinearLayout
    private lateinit var watchStatus: TextView
    private lateinit var watchInterval: EditText
    @Volatile private var watching = false
    @Volatile private var watchGen = 0

    private fun buildWatchPanel(): LinearLayout {
        val box = sectionBox()
        box.addView(tv("מעקב חי", 17f, textMain, bold = true))
        box.addView(tv("דגימה מחזורית של המועמדים. בייט שהשתנה מודגש בכתום. ככה רואים בזמן אמת מה זז כשפותחים דלת או מתדלקים.",
            13f, textSub))
        val iv = input("מרווח בין סבבי דגימה (מילישניות)", "500", numeric = true)
        watchInterval = iv.second; box.addView(iv.first); box.addView(iv.second)
        box.addView(hrow(
            rowButton("התחל מעקב", primary = true) { startWatch() },
            rowButton("עצור") { stopWatch(); watchStatus.text = "המעקב הופסק" }
        ))
        box.addView(hrow(
            rowButton("הוסף מועמדים מוכנים") {
                var n = 0; for (p in PidUtil.presets.take(6)) if (addToWatch(p, save = false)) n++
                saveWatch(); renderWatchRows(); toast("נוספו $n")
            },
            rowButton("נקה רשימה") { stopWatch(); watchItems.clear(); saveWatch(); renderWatchRows() }
        ))
        watchStatus = tv("", 14f, accent, bold = true)
        box.addView(watchStatus)
        watchListView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(watchListView)
        return box
    }

    private fun addToWatch(cand: Candidate, save: Boolean = true): Boolean {
        if (cand.command.isEmpty()) { toast("אין פקודה"); return false }
        if (watchItems.any { it.candidate.id == cand.id }) return false
        watchItems += WatchItem(cand)
        if (save) { saveWatch(); renderWatchRows() }
        return true
    }

    private fun saveWatch() {
        fun esc(v: String) = v.replace("\\", "\\\\").replace("|", "\\p").replace("\n", " ")
        val lines = watchItems.joinToString("\n") {
            listOf(it.candidate.header, it.candidate.command, it.candidate.label,
                it.candidate.formula, it.candidate.unit).joinToString("|") { f -> esc(f) }
        }
        getSharedPreferences("explorer", MODE_PRIVATE).edit().putString("watch", lines).apply()
    }
    private fun loadWatch() {
        val lines = getSharedPreferences("explorer", MODE_PRIVATE).getString("watch", "") ?: ""
        for (line in lines.lines()) {
            val parts = line.split("|").map { it.replace("\\p", "|").replace("\\\\", "\\") }
            if (parts.size >= 2 && parts[1].isNotEmpty())
                watchItems += WatchItem(Candidate(parts[0], parts[1],
                    parts.getOrElse(2) { "" }, parts.getOrElse(3) { "" }, parts.getOrElse(4) { "" }))
        }
    }

    private fun renderWatchRows() {
        if (!::watchListView.isInitialized) return
        watchListView.removeAllViews()
        if (watchItems.isEmpty()) {
            watchListView.addView(tv("הרשימה ריקה. הוסף מהקונסולה, מהסריקה או מהמועמדים המוכנים.", 13.5f, textSub))
            return
        }
        for (item in watchItems) {
            val row = sectionBox()
            row.addView(tv(item.candidate.display(), 14.5f, textMain, bold = true))
            val valueView = mono("—")
            item.rowView = valueView
            row.addView(valueView)
            row.addView(hrow(
                rowButton("שמור כחיישן") { prefillSensor(item.candidate) },
                rowButton("הסר") {
                    watchItems.remove(item); saveWatch(); renderWatchRows()
                }
            ))
            watchListView.addView(row)
            updateWatchRow(item)
        }
    }

    private fun updateWatchRow(item: WatchItem) {
        val view = item.rowView ?: return
        val bytes = item.lastBytes
        if (bytes == null) { view.text = "ממתין לדגימה…"; return }
        val sb = SpannableStringBuilder()
        bytes.forEachIndexed { i, b ->
            val start = sb.length
            sb.append("%02X".format(b))
            val changed = item.prevBytes != null && (i >= item.prevBytes!!.size || item.prevBytes!![i] != b)
            if (changed) {
                sb.setSpan(ForegroundColorSpan(amber), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            sb.append(" ")
        }
        val value = Formula.eval(item.candidate.formula, bytes)
        if (value != null) sb.append("\nערך: ${"%.3f".format(value)} ${item.candidate.unit}")
        if (item.minValue != null && item.maxValue != null)
            sb.append("\nמינ׳ ${"%.2f".format(item.minValue)} · מקס׳ ${"%.2f".format(item.maxValue)}")
        if (item.lastChangeMs > 0) {
            val ago = (System.currentTimeMillis() - item.lastChangeMs) / 1000
            sb.append("\nשינוי אחרון לפני $ago שנ׳")
        }
        view.text = sb
    }

    private fun startWatch() {
        if (!requireConnected()) return
        if (watchItems.isEmpty()) { toast("הרשימה ריקה"); return }
        if (watching) return
        watching = true
        val gen = ++watchGen
        val interval = watchInterval.text.toString().toLongOrNull()?.coerceIn(100, 10000) ?: 500
        watchStatus.text = "עוקב אחרי ${watchItems.size} מועמדים…"
        Thread {
          try {
            while (watching && gen == watchGen && mode != Mode.NONE) {
                for (item in watchItems.toList()) {
                    if (!watching || gen != watchGen) break
                    val resp = query(item.candidate.header, item.candidate.command, 2500)
                    val payload = PidUtil.payload(item.candidate.command, resp)
                    if (payload != null) {
                        if (item.lastBytes != null && item.lastBytes != payload) {
                            item.prevBytes = item.lastBytes
                            item.lastChangeMs = System.currentTimeMillis()
                        }
                        item.lastBytes = payload
                        Formula.eval(item.candidate.formula, payload)?.let { v ->
                            item.minValue = minOf(item.minValue ?: v, v)
                            item.maxValue = maxOf(item.maxValue ?: v, v)
                        }
                        handler.post { updateWatchRow(item) }
                    }
                }
                Thread.sleep(interval)
            }
          } finally { if (gen == watchGen) watching = false }
            handler.post { if (::watchStatus.isInitialized) watchStatus.text = "המעקב הופסק" }
        }.start()
    }
    private fun stopWatch() { watching = false; watchGen++ }

    // ================= WIZARD =================
    private var wizardTemplate = "דלת"
    private var wizardCandidates: List<Candidate> = emptyList()
    private lateinit var wizardStatus: TextView
    private lateinit var wizardCandidatesView: TextView
    private lateinit var wizardResult: TextView
    private lateinit var eventLabelInput: EditText
    private lateinit var fuelDashInput: EditText
    private lateinit var fuelRefuelInput: EditText
    @Volatile private var recording = false
    @Volatile private var expGen = 0
    private val expSamples = mutableListOf<ExpSample>()
    private val expEvents = mutableListOf<ExpEvent>()
    private var expStartedAt = 0L
    private var lastRanked: List<RankedByte> = emptyList()

    private fun buildWizardPanel(): LinearLayout {
        val box = sectionBox()
        box.addView(tv("ניסוי מודרך — מציאת PID לפי אירוע", 17f, textMain, bold = true))
        box.addView(tv(
            "הרעיון: מקליטים את המועמדים, מסמנים את רגע הפעולה (פתיחת דלת), והאפליקציה מדרגת איזה בייט/ביט השתנה בדיוק אז וחזר בסגירה.\n" +
            "שלבים: 1) בחר תבנית ומועמדים  2) התחל הקלטה והמתן כמה שניות כבסיס  3) סמן אירוע ובצע את הפעולה  4) סמן אירוע הפוך ובצע חזרה  5) סיים ונתח. חזור פעמיים־שלוש לדיוק.",
            13.5f, textSub))
        box.addView(hrow(
            rowButton("תבנית: דלת") { setTemplate("דלת") },
            rowButton("תבנית: דלק") { setTemplate("דלק") },
            rowButton("מותאם אישית") { setTemplate("מותאם אישית") }
        ))
        box.addView(hrow(
            rowButton("מועמדים מוכנים") { usePresetCandidates() },
            rowButton("מרשימת מעקב") {
                wizardCandidates = watchItems.map { it.candidate }
                refreshWizardCandidates()
            },
            rowButton("מתוצאות סריקה") {
                wizardCandidates = store.scanResults(onlyPositive = true)
                    .filter { it.command.startsWith("22") }
                    .distinctBy { it.header + it.command }.take(40)
                    .map { Candidate(it.header, it.command, "מסריקה") }
                refreshWizardCandidates()
            }
        ))
        wizardCandidatesView = tv("", 13f, textSub)
        box.addView(wizardCandidatesView)
        wizardStatus = tv("", 14.5f, accent, bold = true)
        box.addView(wizardStatus)
        box.addView(hrow(
            rowButton("▶ התחל הקלטה (בסיס)", primary = true) { startExperiment() },
            rowButton("⏹ סיים ונתח") { stopExperiment(save = true) }
        ))
        val el = input("תווית אירוע", "פתחתי דלת")
        eventLabelInput = el.second; box.addView(el.first); box.addView(el.second)
        box.addView(hrow(
            rowButton("📍 סמן אירוע", primary = true) { markEvent(eventLabelInput.text.toString()) },
            rowButton("פתחתי דלת") { markEvent("פתחתי דלת") },
            rowButton("סגרתי דלת") { markEvent("סגרתי דלת") }
        ))
        box.addView(button("הדגמה בלבד: החלף מצב דלת מדומה") {
            DemoElm.doorOpen = !DemoElm.doorOpen
            toast(if (DemoElm.doorOpen) "דלת מדומה: פתוחה" else "דלת מדומה: סגורה")
        })
        wizardResult = mono("")
        box.addView(wizardResult)
        box.addView(hrow(
            rowButton("ייצא ניסוי JSON") { exportExperiment(json = true) },
            rowButton("ייצא ניסוי CSV") { exportExperiment(json = false) }
        ))
        box.addView(button("שמור את המועמד המוביל כחיישן שלי") { saveTopRankedAsSensor() })

        box.addView(tv("אימות מד דלק", 16f, textMain, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) }
        })
        box.addView(tv("הזן מה שלוח השעונים מראה (ליטרים או %) ו/או כמה ליטרים תודלקו, והשווה למועמדי הדלק הנוכחיים.", 13f, textSub))
        val fd = input("דלק בלוח שעונים (ליטרים; אם % — סמן % בסוף, למשל 62%)", "")
        fuelDashInput = fd.second; box.addView(fd.first); box.addView(fd.second)
        val fr = input("ליטרים שתודלקו עכשיו (אופציונלי)", "", numeric = true)
        fuelRefuelInput = fr.second; box.addView(fr.first); box.addView(fr.second)
        box.addView(button("השווה מועמדי דלק עכשיו") { fuelValidation() })
        setTemplate("דלת")
        return box
    }

    private fun setTemplate(t: String) {
        wizardTemplate = t
        if (::eventLabelInput.isInitialized) {
            eventLabelInput.setText(when (t) {
                "דלת" -> "פתחתי דלת"; "דלק" -> "תדלקתי"; else -> "אירוע"
            })
        }
        usePresetCandidates()
    }

    private fun usePresetCandidates() {
        wizardCandidates = when (wizardTemplate) {
            "דלת" -> PidUtil.presets.filter {
                it.command == "22B002" || it.command == "22B00A"
            }
            "דלק" -> PidUtil.presets.filter { it.command in setOf("012F", "22B002", "015E") }
            else -> watchItems.map { it.candidate }.ifEmpty { PidUtil.presets.take(4) }
        }
        refreshWizardCandidates()
    }

    private fun refreshWizardCandidates() {
        if (!::wizardCandidatesView.isInitialized) return
        wizardCandidatesView.text = if (wizardCandidates.isEmpty())
            "אין מועמדים — בחר מקור מועמדים למעלה."
        else "מועמדים (${wizardCandidates.size}):\n" +
            wizardCandidates.joinToString("\n") { "• ${it.display()}" }
    }

    private fun startExperiment() {
        if (!requireConnected()) return
        if (wizardCandidates.isEmpty()) { toast("אין מועמדים לניסוי"); return }
        if (recording) { toast("כבר מקליט"); return }
        synchronized(expSamples) { expSamples.clear() }
        synchronized(expEvents) { expEvents.clear() }
        expStartedAt = System.currentTimeMillis()
        recording = true
        val gen = ++expGen
        wizardStatus.text = "מקליט בסיס… המתן כ־5 שניות בלי לגעת, ואז סמן אירוע ובצע את הפעולה."
        wizardResult.text = ""
        val candidates = wizardCandidates
        Thread {
          try {
            while (recording && gen == expGen && mode != Mode.NONE) {
                for (cand in candidates) {
                    if (!recording || gen != expGen) break
                    val resp = query(cand.header, cand.command, 2500)
                    val payload = PidUtil.payload(cand.command, resp)
                    if (payload != null) {
                        synchronized(expSamples) {
                            if (expSamples.size < 30000)
                                expSamples += ExpSample(System.currentTimeMillis(), cand.id, payload)
                        }
                    }
                }
                val n = synchronized(expSamples) { expSamples.size }
                val ev = synchronized(expEvents) { expEvents.size }
                handler.post {
                    if (recording) wizardStatus.text =
                        "מקליט… $n דגימות · $ev אירועים מסומנים. סמן אירוע הפוך כדי לאמת חזרה לערך המקורי."
                }
                Thread.sleep(250)
            }
          } finally { if (gen == expGen) recording = false }
        }.start()
    }

    private fun markEvent(label: String) {
        if (!recording) { toast("קודם התחל הקלטה"); return }
        val clean = label.ifBlank { "אירוע" }
        synchronized(expEvents) { expEvents += ExpEvent(System.currentTimeMillis(), clean) }
        ExplorerLog.log("EVENT $clean")
        toast("סומן: $clean — עכשיו בצע את הפעולה בפועל")
    }

    private fun stopExperiment(save: Boolean) {
        if (!recording) return
        recording = false; expGen++
        if (!save) return
        val samples = synchronized(expSamples) { expSamples.toList() }
        val events = synchronized(expEvents) { expEvents.toList() }
        if (events.isEmpty()) {
            wizardStatus.text = "ההקלטה הופסקה בלי אירועים מסומנים — אין מה לנתח."
            return
        }
        wizardStatus.text = "מנתח…"
        // Analysis + text building + DB write off the UI thread
        // (up to 30k samples).
        Thread {
            val ranked = ExperimentAnalysis.rank(samples, events)
            val resultText = buildString {
                append("ניתוח: ${samples.size} דגימות, ${events.size} אירועים\n")
                append(events.joinToString("\n") { "📍 ${it.label}" } + "\n\n")
                if (ranked.isEmpty())
                    append("לא נמצא בייט שעוקב אחרי האירועים. נסה: יותר מועמדים (סריקת DID רחבה), חזרות נוספות, או מודול אחר.")
                else {
                    append("המועמדים המובילים:\n")
                    for ((i, r) in ranked.take(12).withIndex()) {
                        val what = if (r.bit < 0) "בייט ${'A' + r.byteIndex}" else "בייט ${'A' + r.byteIndex} ביט ${r.bit}"
                        append("${i + 1}. ${r.candidateId} · $what · ציון ${"%.2f".format(java.util.Locale.US, r.score)}\n")
                        append("   ערכים: ${r.after}\n   ${r.note}\n")
                    }
                    append("\nציון גבוה + חזרה לערך המקורי = כנראה זה הנתון שחיפשת. שמור אותו כחיישן או שלח לי את הייצוא.")
                }
            }
            val eventsJson = events.joinToString(",", "[", "]") {
                "{\"t\":${it.tMs},\"label\":\"${jsonEsc(it.label)}\"}"
            }
            val samplesText = samples.joinToString("\n") {
                "${it.tMs},${it.candidateId},${PidUtil.hexCompact(it.bytes)}"
            }
            store.saveExperiment("ניסוי $wizardTemplate", wizardTemplate, eventsJson, samplesText, resultText)
            handler.post {
                lastRanked = ranked
                wizardResult.text = resultText
                wizardStatus.text = "הניתוח הסתיים — הניסוי נשמר"
            }
        }.start()
    }

    private fun jsonEsc(v: String): String = v
        .replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")

    private fun saveTopRankedAsSensor() {
        val top = lastRanked.firstOrNull()
        if (top == null) { toast("אין תוצאת ניתוח עדיין — הרץ ניסוי קודם"); return }
        val parts = top.candidateId.split(":")
        val header = parts.getOrElse(0) { "" }.let { if (it == "7DF") "" else it }
        val command = parts.getOrElse(1) { "" }
        val letter = 'A' + top.byteIndex
        val formula = if (top.bit < 0) "$letter" else "($letter>>${top.bit})&1"
        prefillSensor(Candidate(header, command,
            if (wizardTemplate == "דלת") "דלת פתוחה" else "חיישן מניסוי", formula,
            if (wizardTemplate == "דלת") "" else ""))
    }

    private fun experimentExportText(json: Boolean): String? {
        val samples = synchronized(expSamples) { expSamples.toList() }
        val events = synchronized(expEvents) { expEvents.toList() }
        if (samples.isEmpty() && store.experiments().isEmpty()) return null
        val useSamples = samples.ifEmpty {
            // fall back to latest saved experiment samples text
            return if (json) {
                val e = store.experiments().firstOrNull() ?: return null
                "{\"template\":\"${jsonEsc(e.template)}\",\"events\":${e.eventsJson},\"result\":\"${jsonEsc(e.resultText)}\",\"samples_csv\":\"${jsonEsc(e.samplesText)}\"}"
            } else store.experiments().firstOrNull()?.samplesText
        }
        return if (json) buildString {
            append("{\"app\":\"OBD Companion PID Explorer\",\"template\":\"$wizardTemplate\",")
            append("\"vehicle\":\"${jsonEsc(profile.vehicleName)}\",\"started_at_ms\":$expStartedAt,")
            append("\"candidates\":[${wizardCandidates.joinToString(",") { "\"${it.id}\"" }}],")
            append("\"events\":[${events.joinToString(",") { "{\"t\":${it.tMs},\"label\":\"${jsonEsc(it.label)}\"}" }}],")
            append("\"samples\":[")
            append(useSamples.joinToString(",") {
                "{\"t\":${it.tMs},\"candidate\":\"${it.candidateId}\",\"bytes\":\"${PidUtil.hexCompact(it.bytes)}\"}"
            })
            append("]}")
        } else buildString {
            append("timestamp_ms,kind,candidate_or_label,bytes_hex\n")
            val merged = (useSamples.map { Triple(it.tMs, "sample", "${it.candidateId},${PidUtil.hexCompact(it.bytes)}") } +
                events.map { Triple(it.tMs, "event", "\"${it.label}\",") }).sortedBy { it.first }
            for ((t, kind, rest) in merged) append("$t,$kind,$rest\n")
        }
    }

    private fun exportExperiment(json: Boolean) {
        Thread {
            val text = experimentExportText(json)
            handler.post {
                if (text == null) toast("אין ניסוי לייצוא — הרץ ניסוי קודם")
                else shareTextFile("obd-experiment-${stamp()}.${if (json) "json" else "csv"}", text,
                    if (json) "application/json" else "text/csv")
            }
        }.start()
    }

    private fun fuelValidation() {
        if (!requireConnected()) return
        val dashRaw = fuelDashInput.text.toString().trim()
        val refueled = fuelRefuelInput.text.toString().toDoubleOrNull()
        val dashLiters: Double? = when {
            dashRaw.endsWith("%") -> dashRaw.dropLast(1).toDoubleOrNull()?.let { it / 100 * profile.tankLiters }
            else -> dashRaw.toDoubleOrNull()
        }
        val candidates = PidUtil.presets.filter { it.command in setOf("012F", "22B002") } +
            wizardCandidates.filter { it.command in setOf("012F", "22B002") }
        val unique = candidates.distinctBy { it.id }
        wizardStatus.text = "מודד מועמדי דלק…"
        Thread {
            val sb = StringBuilder()
            sb.append("אימות מד דלק (מיכל ${"%.0f".format(profile.tankLiters)} ל׳")
            if (dashLiters != null) sb.append(" · בלוח: ${"%.1f".format(dashLiters)} ל׳")
            if (refueled != null) sb.append(" · תודלקו: ${"%.1f".format(refueled)} ל׳")
            sb.append(")\n")
            for (cand in unique) {
                val resp = query(cand.header, cand.command, 4000)
                val payload = PidUtil.payload(cand.command, resp)
                if (payload == null) {
                    sb.append("• ${cand.display()}: אין תשובה\n"); continue
                }
                val value = Formula.eval(cand.formula, payload)
                val liters = when {
                    cand.command == "012F" && value != null -> value / 100 * profile.tankLiters
                    else -> value
                }
                sb.append("• ${cand.display()}: בייטים ${PidUtil.hex(payload)}")
                if (liters != null) {
                    sb.append(" → ${"%.1f".format(liters)} ל׳ (${"%.0f".format(liters / profile.tankLiters * 100)}%)")
                    if (dashLiters != null) sb.append(" · שגיאה מול הלוח: ${"%+.1f".format(liters - dashLiters)} ל׳")
                }
                sb.append("\n")
            }
            sb.append("\nהמועמד עם השגיאה הקטנה ביותר, שגם זז בכמות התדלוק, הוא מד הדלק הנכון.")
            handler.post { wizardResult.text = sb.toString(); wizardStatus.text = "אימות הדלק הסתיים" }
        }.start()
    }

    // ================= SENSORS =================
    private lateinit var sensorsListView: LinearLayout
    private lateinit var sensorName: EditText
    private lateinit var sensorHeader: EditText
    private lateinit var sensorCommand: EditText
    private lateinit var sensorFormula: EditText
    private lateinit var sensorUnit: EditText
    private var editingSensorId: Long = -1

    private fun buildSensorsPanel(): LinearLayout {
        val box = sectionBox()
        box.addView(tv("החיישנים שלי", 17f, textMain, bold = true))
        box.addView(tv("PID/DID שמצאת נשמר כאן ומופיע במסך הראשי עם ערך חי בזמן מעקב.", 13f, textSub))
        val n = input("שם (למשל: דלת נהג פתוחה)", "", numeric = false); sensorName = n.second
        val h = input("כתובת מודול (ריק = 7DF)", ""); sensorHeader = h.second
        val c = input("פקודה Hex", ""); sensorCommand = c.second
        val f = input("נוסחה על בייטים A,B,C…", "A"); sensorFormula = f.second
        val u = input("יחידה (למשל ל׳, °C, ריק לכן/לא)", "", numeric = false); sensorUnit = u.second
        listOf(n, h, c, f, u).forEach { box.addView(it.first); box.addView(it.second) }
        box.addView(hrow(
            rowButton("שמור חיישן", primary = true) { saveSensor() },
            rowButton("בדוק עכשיו") { testSensor() }
        ))
        sensorsListView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(sensorsListView)
        return box
    }

    private fun prefillSensor(cand: Candidate) {
        sensorName.setText(cand.label.ifEmpty { "חיישן ${cand.command}" })
        sensorHeader.setText(cand.header)
        sensorCommand.setText(cand.command)
        sensorFormula.setText(cand.formula.ifEmpty { "A" })
        sensorUnit.setText(cand.unit)
        editingSensorId = -1
        showPanel("sensors")
        toast("מלא שם ולחץ שמור חיישן")
    }

    private fun saveSensor() {
        val name = sensorName.text.toString().trim()
        val command = sensorCommand.text.toString().trim().uppercase().replace(" ", "")
        if (name.isEmpty() || command.isEmpty()) { toast("צריך שם ופקודה"); return }
        PidSafety.check(command)?.let { toast(it); return }
        val header = sensorHeader.text.toString().trim().uppercase()
        PidSafety.checkHeader(header)?.let { toast(it); return }
        val formula = sensorFormula.text.toString().trim()
        val unit = sensorUnit.text.toString().trim()
        if (editingSensorId > 0)
            store.updateCustomSensor(CustomSensor(editingSensorId, name, header, command, formula, unit))
        else store.addCustomSensor(name, header, command, formula, unit)
        editingSensorId = -1
        toast("החיישן נשמר ויופיע במסך הראשי בזמן מעקב")
        refreshSensors()
    }

    private fun testSensor() {
        if (!requireConnected()) return
        val cand = Candidate(sensorHeader.text.toString().trim().uppercase(),
            sensorCommand.text.toString().trim().uppercase().replace(" ", ""),
            formula = sensorFormula.text.toString().trim(), unit = sensorUnit.text.toString().trim())
        PidSafety.check(cand.command)?.let { toast(it); return }
        PidSafety.checkHeader(cand.header)?.let { toast(it); return }
        Thread {
            val resp = query(cand.header, cand.command, 4000)
            val payload = PidUtil.payload(cand.command, resp)
            val value = payload?.let { Formula.eval(cand.formula, it) }
            handler.post {
                AlertDialog.Builder(this).setTitle("בדיקת חיישן")
                    .setMessage(if (payload == null) "אין תשובה מהרכב לפקודה זו."
                        else "בייטים: ${PidUtil.hex(payload)}\nערך: ${value?.let { "%.3f".format(it) } ?: "—"} ${cand.unit}")
                    .setPositiveButton("סגור", null).show()
            }
        }.start()
    }

    private fun refreshSensors() {
        if (!::sensorsListView.isInitialized) return
        sensorsListView.removeAllViews()
        val sensors = store.customSensors()
        if (sensors.isEmpty()) {
            sensorsListView.addView(tv("עדיין אין חיישנים שמורים. מצא PID בניסוי או בקונסולה ושמור אותו כאן.", 13.5f, textSub))
            return
        }
        for (sensor in sensors) {
            val row = sectionBox()
            val live = LiveState.customValues[sensor.id.toString()]
            row.addView(tv("${sensor.name}${live?.let { "  ·  $it" } ?: ""}", 15f, textMain, bold = true))
            row.addView(mono("${sensor.header.ifEmpty { "7DF" }} ${sensor.command}   ${sensor.formula} ${sensor.unit}"))
            row.addView(hrow(
                rowButton("ערוך") {
                    editingSensorId = sensor.id
                    sensorName.setText(sensor.name); sensorHeader.setText(sensor.header)
                    sensorCommand.setText(sensor.command); sensorFormula.setText(sensor.formula)
                    sensorUnit.setText(sensor.unit)
                },
                rowButton("מחק") {
                    AlertDialog.Builder(this).setTitle("למחוק את החיישן?")
                        .setMessage(sensor.name)
                        .setPositiveButton("מחק") { _, _ -> store.deleteCustomSensor(sensor.id); refreshSensors() }
                        .setNegativeButton("ביטול", null).show()
                }
            ))
            sensorsListView.addView(row)
        }
    }

    // ================= LOG =================
    private lateinit var logStatus: TextView
    private lateinit var logTail: TextView
    private lateinit var logToggle: CheckBox

    private fun buildLogPanel(): LinearLayout {
        val box = sectionBox()
        box.addView(tv("לוג חיפוש", 17f, textMain, bold = true))
        box.addView(tv("כל שאילתה ותשובה במסך החיפוש נרשמות עם חותמת זמן (מילישניות). הקובץ מסתובב ב־5MB. שלח אותו אליי לניתוח אם משהו לא ברור.",
            13f, textSub))
        logToggle = CheckBox(this).apply {
            text = "רישום לוג פעיל"; isChecked = ExplorerLog.enabled; setTextColor(textMain)
            setOnCheckedChangeListener { _, on -> ExplorerLog.setEnabled(this@ExplorerActivity, on); refreshLogPanel() }
        }
        box.addView(logToggle)
        logStatus = tv("", 14f, accent, bold = true)
        box.addView(logStatus)
        box.addView(hrow(
            rowButton("שתף קובץ לוג", primary = true) { shareLogFile() },
            rowButton("רענן תצוגה") { refreshLogPanel() },
            rowButton("נקה לוג") { ExplorerLog.clear(); refreshLogPanel(); toast("הלוג נוקה") }
        ))
        logTail = mono("")
        box.addView(logTail)
        return box
    }

    private fun refreshLogPanel() {
        if (!::logStatus.isInitialized) return
        logStatus.text = "גודל לוג: ${ExplorerLog.sizeKb()}KB · ${if (ExplorerLog.enabled) "רישום פעיל" else "רישום כבוי"}"
        logTail.text = ExplorerLog.tail().ifEmpty { "(הלוג ריק עדיין)" }
    }

    private fun shareLogFile() {
        val f = ExplorerLog.file()
        if (f == null || !f.exists() || f.length() == 0L) { toast("הלוג ריק"); return }
        shareFile(f, "text/plain")
    }

    // ---------- sharing helpers ----------
    private fun stamp(): String = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())

    private fun shareTextFile(name: String, content: String, mime: String) {
        try {
            val dir = File(cacheDir, "shared").apply { mkdirs() }
            val f = File(dir, name)
            f.writeText(content)
            shareFile(f, mime)
        } catch (e: Exception) { toast("הייצוא נכשל: ${e.message}") }
    }

    private fun shareFile(f: File, mime: String) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, f.name)
                // ClipData carries the read grant through the chooser;
                // the flag alone is dropped for the chosen target.
                clipData = ClipData.newUri(contentResolver, f.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "שיתוף ${f.name}").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (e: Exception) { toast("השיתוף נכשל: ${e.message}") }
    }
}

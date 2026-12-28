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
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * PID Explorer, redesigned v1.8: one question, clear steps, one primary
 * action per step. No tabs.
 *   connect -> what are we hunting (name + behaviour + A/B state names)
 *   -> candidates (manufacturer pack / auto scan / manual, each probed
 *      answering or not) -> guided recording (state machine in
 *      GuidedExperiment) -> evidence verdict -> verify live / save as
 *      sensor / share one package. "New experiment" resets everything.
 * Read-only: PidSafety whitelist. One sampling engine serves candidate
 * probing, recording and live verification.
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
    private val accent get() = if (night) Color.parseColor("#5EEAD4") else Color.parseColor("#0A5C5C")
    private val amber = Color.parseColor("#B97A1B")
    private val red = Color.parseColor("#C0392B")

    private enum class Mode { NONE, SERVICE, OWN, DEMO }
    private enum class Step { CONNECT, SETUP, CANDIDATES, RECORD, RESULT }
    @Volatile private var mode = Mode.NONE
    @Volatile private var step = Step.CONNECT
    private var ownTransport: Transport? = null
    private var ownElm: Elm? = null
    @Volatile private var currentHeader = "7DF"
    @Volatile private var forceHeader = true
    private val queryLock = Object()
    @Volatile private var sessionGen = 0
    @Volatile private var connecting = false
    @Volatile private var leaseToken = 0L

    // ---- experiment definition ----
    private var expName = ""
    private var behavior = BehaviorType.TOGGLE
    private var nameA = "מצב א׳"
    private var nameB = "מצב ב׳"
    private var knownA: Double? = null
    private var knownB: Double? = null
    private val exp = GuidedExperiment()
    private var candidates: List<Candidate> = emptyList()
    /** candidate id -> (answering, classification label) from probing. */
    private val probeStatus = mutableMapOf<String, Pair<Boolean, String>>()
    private var chosenRanked = 0
    @Volatile private var engineGen = 0
    @Volatile private var scanning = false
    @Volatile private var scanCancel = false
    private var phaseStartMs = 0L
    private var cycleMsEma = 0.0
    private val coverage = mutableMapOf<String, IntArray>() // id -> [attempts, answers]
    @Volatile private var verifying = false
    // v1.9 verify challenge state: save is gated on passing it.
    private var challenge: VerifyChallenge? = null
    private var challengePassedKey: String? = null
    @Volatile private var liveVerifyValue: Int? = null
    @Volatile private var liveVerifyAtMs: Long = 0

    private lateinit var statusView: TextView
    private lateinit var stepView: TextView
    private lateinit var body: LinearLayout

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, radius: Int = 14): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        profile = Profile(this); store = Store(this)
        ExplorerLog.init(this)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        restoreDraft()
        buildUi()
        if (LiveState.demo && LiveState.serviceRunning) connect(demoWanted = true)
        else if (LiveState.serviceRunning && ObdService.activeElm != null) connect(demoWanted = false)
    }

    override fun onPause() { saveDraft(); super.onPause() }

    override fun onDestroy() {
        scanCancel = true; engineGen++; verifying = false
        disconnect()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun saveDraft() {
        getSharedPreferences("explorer", MODE_PRIVATE).edit()
            .putString("draftName", expName).putString("draftBehavior", behavior.name)
            .putString("draftA", nameA).putString("draftB", nameB)
            .putString("draftCandidates", candidates.joinToString("\n") {
                listOf(it.header, it.command, it.label, it.formula, it.unit)
                    .joinToString("|") { f -> f.replace("|", " ").replace("\n", " ") }
            }).apply()
    }
    private fun restoreDraft() {
        val p = getSharedPreferences("explorer", MODE_PRIVATE)
        expName = p.getString("draftName", "") ?: ""
        behavior = try { BehaviorType.valueOf(p.getString("draftBehavior", "TOGGLE")!!) }
            catch (_: Exception) { BehaviorType.TOGGLE }
        nameA = p.getString("draftA", "מצב א׳") ?: "מצב א׳"
        nameB = p.getString("draftB", "מצב ב׳") ?: "מצב ב׳"
        candidates = (p.getString("draftCandidates", "") ?: "").lines()
            .mapNotNull { line ->
                val parts = line.split("|")
                if (parts.size >= 2 && parts[1].isNotEmpty())
                    Candidate(parts[0], parts[1], parts.getOrElse(2) { "" },
                        parts.getOrElse(3) { "" }, parts.getOrElse(4) { "" }) else null
            }
    }

    // ---------- connection (lease-based ownership, v1.8) ----------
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
                    mode = Mode.DEMO; currentHeader = "7DF"; forceHeader = true
                    setStatus("מצב הדגמה — נתונים מדומים. אפשר לתרגל את כל הזרימה בלי רכב.")
                }
                LiveState.serviceRunning && ObdService.activeElm != null -> {
                    leaseToken = ObdService.acquireExplorerLease()
                    mode = Mode.SERVICE; currentHeader = "7DF"; forceHeader = true
                    setStatus("מחובר דרך שירות המעקב — דגימת הלוח מושהית בזמן החיפוש")
                }
                LiveState.serviceRunning -> setStatus("שירות המעקב רץ אבל עדיין לא מחובר לרכב — המתן לחיבור, או עצור מעקב ונסה שוב, או הפעל הדגמה")
                profile.adapterMac.isEmpty() -> setStatus("לא נבחר מתאם — בחר מתאם במסך הראשי, או הפעל הדגמה")
                else -> {
                    val t: Transport = if (profile.adapterTransport == "ble") BleTransport(this) else ClassicTransport(this)
                    val elm = Elm(t)
                    val ok = try { t.connect(profile.adapterMac, elm) } catch (e: Exception) { false }
                    if (ok && elm.init()) {
                        ownTransport = t; ownElm = elm; mode = Mode.OWN
                        currentHeader = "7DF"; forceHeader = true
                        setStatus("מחובר למתאם ${profile.adapterName} (חיבור עצמאי של מסך החיפוש)")
                    } else {
                        try { t.close() } catch (_: Exception) {}
                        setStatus("החיבור נכשל — בדוק שהמתאם מחובר, סוויץ׳ דלוק, ואין אפליקציה אחרת שמחזיקה אותו")
                    }
                }
            }
            if (gen != sessionGen) {
                // Disconnected/destroyed while connecting: do not resurrect.
                if (mode == Mode.SERVICE) ObdService.releaseExplorerLease(leaseToken)
                try { ownTransport?.close() } catch (_: Exception) {}
                ownTransport = null; ownElm = null; mode = Mode.NONE
            } else if (mode != Mode.NONE) {
                handler.post { if (step == Step.CONNECT) goto(Step.SETUP) }
            }
          } finally { connecting = false }
        }.start()
    }

    private fun disconnect() {
        sessionGen++; scanCancel = true; engineGen++; verifying = false
        val wasMode = mode
        val transport = ownTransport; val elm = ownElm; val token = leaseToken
        mode = Mode.NONE; ownTransport = null; ownElm = null; leaseToken = 0
        setStatus("לא מחובר")
        if (wasMode == Mode.NONE) return
        // Restore adapter state BEFORE releasing the lease / closing:
        // leaving ATSH7C6 + ATCRA7CE behind froze dashboard polling.
        Thread {
            synchronized(queryLock) {
                try {
                    val restore = listOf("ATAR", "ATSH7DF", "ATE0", "ATL0", "ATS0", "ATH0", "ATAT1", "ATSP0")
                    when (wasMode) {
                        Mode.SERVICE -> ObdService.activeElm?.let { e -> restore.forEach { e.cmd(it, 2000) } }
                        Mode.OWN -> elm?.let { e -> restore.forEach { e.cmd(it, 2000) } }
                        Mode.DEMO -> { DemoElm.cmd("ATAR"); DemoElm.cmd("ATSH7DF") }
                        Mode.NONE -> {}
                    }
                } catch (_: Exception) {}
            }
            // Token-checked release: an old session can never release a
            // newer session's lease (v1.8).
            if (wasMode == Mode.SERVICE) ObdService.releaseExplorerLease(token)
            try { transport?.close() } catch (_: Exception) {}
            currentHeader = "7DF"; forceHeader = true
        }.start()
    }

    private fun rawCmd(command: String, timeoutMs: Long): String = when (mode) {
        Mode.DEMO -> DemoElm.cmd(command, timeoutMs)
        Mode.SERVICE -> ObdService.activeElm?.cmd(command, timeoutMs) ?: ""
        Mode.OWN -> ownElm?.cmd(command, timeoutMs) ?: ""
        Mode.NONE -> ""
    }

    /** Synchronized, header-aware, safety-checked query. Worker threads only. */
    private fun query(header: String, command: String, timeoutMs: Long = 3000): String {
        val cmd = command.uppercase().replace(" ", "")
        PidSafety.check(cmd)?.let { return "BLOCKED: $it" }
        PidSafety.checkHeader(header)?.let { return "BLOCKED: $it" }
        if (mode == Mode.SERVICE && !ObdService.renewExplorerLease(leaseToken)) {
            // Lease expired while idle (90s without a query): re-acquire
            // before touching the adapter, never query unowned.
            leaseToken = ObdService.acquireExplorerLease()
        }
        synchronized(queryLock) {
            val targetHeader = header.uppercase().ifEmpty { "7DF" }
            if (forceHeader || targetHeader != currentHeader) {
                val ok = rawCmd("ATSH$targetHeader", 2000).uppercase().contains("OK")
                if (targetHeader == "7DF") rawCmd("ATAR", 2000)
                else targetHeader.toIntOrNull(16)?.let { rawCmd("ATCRA%03X".format(it + 8), 2000) }
                // Only trust the header state when the adapter acked it;
                // otherwise re-apply on the next query (v1.8).
                currentHeader = targetHeader; forceHeader = !ok
            }
            val resp = rawCmd(cmd, timeoutMs)
            when {
                cmd.startsWith("ATSH") && cmd.length == 7 -> {
                    currentHeader = cmd.substring(4); forceHeader = true
                }
                cmd.startsWith("ATCRA") || cmd == "ATAR" -> forceHeader = true
            }
            ExplorerLog.log("TX $targetHeader $cmd | RX ${resp.replace("\r", " ").replace("\n", " ").trim()}")
            return resp
        }
    }

    private fun requireConnected(): Boolean {
        if (mode == Mode.NONE) { toast("קודם התחבר לרכב או הפעל הדגמה"); goto(Step.CONNECT); return false }
        return true
    }

    // ---------- one sampling engine (probe / record / verify) ----------
    /**
     * Sample [cands] round-robin until [gen] is stale or mode drops.
     * onSample(candidate, payloadOrNull, requestStartMs, cycleMs) is
     * called on the worker thread; UI updates are the caller's job.
     */
    private fun samplingLoop(cands: List<Candidate>, gen: Int, intervalMs: Long = 200,
                             onSample: (Candidate, List<Int>?, Long, Long) -> Unit) {
        while (gen == engineGen && mode != Mode.NONE) {
            val cycleStart = System.currentTimeMillis()
            for (cand in cands) {
                if (gen != engineGen || mode == Mode.NONE) return
                val t0 = System.currentTimeMillis()
                val resp = query(cand.header, cand.command, 2500)
                val payload = PidUtil.payload(cand.command, resp)
                synchronized(coverage) {
                    val c = coverage.getOrPut(cand.id) { intArrayOf(0, 0) }
                    c[0]++; if (payload != null) c[1]++
                }
                onSample(cand, payload, t0, System.currentTimeMillis() - cycleStart)
            }
            val cycleMs = System.currentTimeMillis() - cycleStart
            cycleMsEma = if (cycleMsEma == 0.0) cycleMs.toDouble()
                else cycleMsEma * 0.7 + cycleMs * 0.3
            val rest = intervalMs - cycleMs
            if (rest > 0) try { Thread.sleep(rest) } catch (_: InterruptedException) { return }
        }
    }

    private fun coverageText(): String {
        val snap = synchronized(coverage) { coverage.mapValues { it.value.copyOf() } }
        if (snap.isEmpty()) return ""
        val silent = candidates.filter { (snap[it.id]?.get(1) ?: 0) == 0 }
        return buildString {
            append("קצב סבב: ${"%.1f".format(Locale.US, cycleMsEma / 1000)} שנ׳")
            if (silent.isNotEmpty())
                append(" · לא עונים: ${silent.joinToString(", ") { it.id }}")
        }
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
        typeface = Typeface.MONOSPACE; layoutDirection = View.LAYOUT_DIRECTION_LTR
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
    }
    private fun button(text: String, primary: Boolean = false, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text; isAllCaps = false; textSize = 15f; minHeight = dp(50)
            background = rounded(if (primary) teal else cardBg)
            setTextColor(if (primary) Color.WHITE else accent)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        }
    private fun rowButton(text: String, primary: Boolean = false, onClick: () -> Unit): Button =
        button(text, primary, onClick).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { topMargin = dp(8); marginEnd = dp(5) }
        }
    private fun hrow(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; views.forEach { addView(it) }
    }
    private fun input(label: String, value: String = "", numeric: Boolean = false): Pair<TextView, EditText> {
        val edit = EditText(this).apply {
            setText(value); setTextColor(textMain); textSize = 15f
            if (numeric) inputType = InputType.TYPE_CLASS_NUMBER or
                InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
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
    private fun addInput(box: LinearLayout, p: Pair<TextView, EditText>) {
        box.addView(p.first); box.addView(p.second)
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(28)); setBackgroundColor(bg)
        }
        root.addView(tv("חיפוש PID", 26f, textMain, bold = true))
        root.addView(tv("שאלה אחת בכל פעם: מה מחפשים, מי המועמדים, מקליטים פעולה וחזרה, ומקבלים תשובה עם ראיות. קריאה בלבד.",
            13.5f, textSub))
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = rounded(teal, 18)
            setPadding(dp(16), dp(13), dp(16), dp(13))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        statusView = tv("לא מחובר", 16f, Color.WHITE, bold = true)
        statusCard.addView(statusView)
        statusCard.addView(tv("⚠ בטיחות: רק כשהרכב חונה, סוויץ׳ דלוק. פקודות כתיבה/מחיקה חסומות בקוד.",
            12.5f, Color.parseColor("#CFE8E8")))
        root.addView(statusCard)
        stepView = tv("", 12.5f, accent, bold = true)
        root.addView(stepView)
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(body)
        val scroll = ScrollView(this).apply { setBackgroundColor(bg); addView(root) }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
        setContentView(scroll)
        renderStep()
    }

    private fun goto(s: Step) { step = s; handler.post { renderStep() } }

    private fun renderStep() {
        if (!::body.isInitialized) return
        val names = listOf("חיבור", "שאלה", "מועמדים", "הקלטה", "תוצאה")
        stepView.text = names.mapIndexed { i, n ->
            if (i == step.ordinal) "● $n" else n
        }.joinToString(" ← ")
        body.removeAllViews()
        when (step) {
            Step.CONNECT -> buildConnectStep()
            Step.SETUP -> buildSetupStep()
            Step.CANDIDATES -> buildCandidatesStep()
            Step.RECORD -> buildRecordStep()
            Step.RESULT -> buildResultStep()
        }
    }

    // ================= STEP 1: connect =================
    private fun buildConnectStep() {
        val box = sectionBox()
        box.addView(tv("שלב 1 — חיבור", 17f, textMain, bold = true))
        box.addView(tv("התחבר לרכב החונה, או תרגל בהדגמה עם נתונים מדומים.", 13.5f, textSub))
        if (mode == Mode.NONE) {
            box.addView(button("התחבר לרכב", primary = true) { connect(demoWanted = false) })
            box.addView(button("הדגמה (בלי רכב)") { connect(demoWanted = true) })
        } else {
            box.addView(button("המשך: מה מחפשים", primary = true) { goto(Step.SETUP) })
            box.addView(button("נתק") { disconnect(); goto(Step.CONNECT) })
        }
        body.addView(box)
        body.addView(advancedBox())
    }

    // ================= STEP 2: what are we hunting =================
    private fun buildSetupStep() {
        val box = sectionBox()
        box.addView(tv("שלב 2 — מה מחפשים?", 17f, textMain, bold = true))
        val name = input("שם החיפוש (למשל: דלת נהג, לחץ צמיגים, טמפרטורת גיר)", expName)
        addInput(box, name)
        box.addView(tv("סוג התנהגות:", 14f, textMain, bold = true))
        val behaviorButtons = mutableListOf<Pair<BehaviorType, Button>>()
        for (b in BehaviorType.values()) {
            val btn = button("${b.labelHe} — ${b.hintHe}", primary = b == behavior) {
                behavior = b
                behaviorButtons.forEach { (t, bb) ->
                    bb.background = rounded(if (t == b) teal else cardBg)
                    bb.setTextColor(if (t == b) Color.WHITE else accent)
                }
            }
            behaviorButtons += b to btn
            box.addView(btn)
        }
        val a = input("שם מצב א׳ (למשל: דלת סגורה)", nameA)
        val bb = input("שם מצב ב׳ (למשל: דלת פתוחה)", nameB)
        addInput(box, a); addInput(box, bb)
        val ka = input("ערך ידוע במצב א׳ (רק לערך משתנה, אופציונלי)", knownA?.toString() ?: "", numeric = true)
        val kb = input("ערך ידוע במצב ב׳ (רק לערך משתנה, אופציונלי)", knownB?.toString() ?: "", numeric = true)
        addInput(box, ka); addInput(box, kb)
        box.addView(button("המשך: מועמדים", primary = true) {
            expName = name.second.text.toString().trim().ifEmpty { "חיפוש PID" }
            nameA = a.second.text.toString().trim().ifEmpty { "מצב א׳" }
            nameB = bb.second.text.toString().trim().ifEmpty { "מצב ב׳" }
            knownA = ka.second.text.toString().toDoubleOrNull()
            knownB = kb.second.text.toString().toDoubleOrNull()
            saveDraft()
            goto(Step.CANDIDATES)
        })
        box.addView(button("חזרה לחיבור") { goto(Step.CONNECT) })
        body.addView(box)
    }

    // ================= STEP 3: candidates =================
    private lateinit var candidatesView: LinearLayout
    private lateinit var scanStatusView: TextView
    private lateinit var scanModuleInput: EditText
    private lateinit var scanStartInput: EditText
    private lateinit var scanEndInput: EditText

    private fun buildCandidatesStep() {
        val box = sectionBox()
        box.addView(tv("שלב 3 — מועמדים ל״$expName״", 17f, textMain, bold = true))
        box.addView(tv("מועמד הוא כתובת ששואלים שוב ושוב בזמן הפעולה. בחר מקור, ואז נבדוק מי מהם באמת עונה — מי שלא עונה מסומן ולא נכנס להקלטה.",
            13.5f, textSub))
        val (packLabel, pack) = CandidatePacks.forQuestion(expName)
        box.addView(button("חבילה ממוקדת לשאלה: $packLabel (${pack.size} מועמדים)", primary = true) {
            setCandidates(pack)
        })
        box.addView(tv("ממוקד = פחות מודולים לא רלוונטיים ודגימה מהירה. מונים במנוע לא יתחזו לנעילה אם המנוע לא במועמדים.",
            13f, textSub))
        if (profile.hyundaiCluster) {
            box.addView(button("כל חבילת יונדאי/קיה (חלקה לא מאומת — זה מה שבודקים)") {
                setCandidates(PidUtil.presets)
            })
        }
        box.addView(button("מועמדים תקניים בלבד (כל רכב)") {
            setCandidates(PidUtil.presets.filter { it.header.isEmpty() })
        })
        box.addView(tv("סריקה אוטומטית: גילוי מודולים, ואז סריקת DID במודול אחד (עד 512 כתובות, עם זמן משוער). תוצאות נשמרות תוך כדי, לפי סשן.",
            13.5f, textSub))
        val mod = input("מודול לסריקת DID (למשל 7C6 לוח, 770 גוף, 7E0 מנוע)",
            if (profile.hyundaiCluster) "7C6" else "7E0")
        scanModuleInput = mod.second; addInput(box, mod)
        val st = input("מ־DID (Hex)", "B000"); scanStartInput = st.second
        val en = input("עד DID (Hex)", "B0FF"); scanEndInput = en.second
        box.addView(hrow(
            LinearLayout(this).apply { orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f); addView(st.first); addView(st.second) },
            LinearLayout(this).apply { orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f); addView(en.first); addView(en.second) }
        ))
        scanStatusView = tv("", 14f, accent, bold = true)
        box.addView(scanStatusView)
        box.addView(hrow(
            rowButton("סרוק מודולים + DID", primary = true) { autoScan() },
            rowButton("בטל סריקה") { scanCancel = true }
        ))
        box.addView(button("הוסף מועמד ידני (מתקדם)") { manualCandidateDialog() })
        candidatesView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(candidatesView)
        renderCandidates()
        box.addView(button("בדוק מי עונה", primary = true) { probeCandidates() })
        box.addView(button("המשך להקלטה") {
            val answering = candidates.filter { probeStatus[it.id]?.first == true }
            when {
                candidates.isEmpty() -> toast("אין מועמדים — בחר מקור למעלה")
                probeStatus.isEmpty() -> toast("קודם לחץ ״בדוק מי עונה״")
                answering.isEmpty() -> toast("אף מועמד לא עונה — נסה מקור אחר או סריקה")
                answering.size > 8 -> AlertDialog.Builder(this)
                    .setTitle("הרבה מועמדים")
                    .setMessage("${answering.size} מועמדים עונים. סבב דגימה יהיה איטי ופעולה קצרה עלולה להתפספס. להמשיך בכל זאת, או לצמצם?")
                    .setPositiveButton("המשך בכל זאת") { _, _ -> startRecording() }
                    .setNegativeButton("אצמצם", null).show()
                else -> startRecording()
            }
        })
        box.addView(button("חזרה") { goto(Step.SETUP) })
        body.addView(box)
    }

    private fun setCandidates(list: List<Candidate>) {
        candidates = list.distinctBy { it.id }
        probeStatus.clear(); saveDraft(); renderCandidates()
    }

    private fun renderCandidates() {
        if (!::candidatesView.isInitialized) return
        candidatesView.removeAllViews()
        if (candidates.isEmpty()) {
            candidatesView.addView(tv("עדיין אין מועמדים.", 13.5f, textSub)); return
        }
        val answering = candidates.count { probeStatus[it.id]?.first == true }
        candidatesView.addView(tv(when {
            probeStatus.isEmpty() ->
                "עכשיו: לחץ ״בדוק מי עונה״ למטה."
            answering == 0 ->
                "אף מועמד לא עונה — נסה חבילה אחרת או סריקה."
            else ->
                "עכשיו: לחץ ״המשך להקלטה״ ($answering עונים)."
        }, 15f, accent, bold = true))
        candidatesView.addView(tv("מועמדים (${candidates.size}):", 14f, textMain, bold = true))
        for (cand in candidates) {
            val st = probeStatus[cand.id]
            val mark = when {
                st == null -> "· טרם נבדק"
                st.first -> "✓ עונה"
                else -> "✗ לא עונה (${st.second})"
            }
            val color = when { st == null -> textSub; st.first -> accent; else -> red }
            candidatesView.addView(tv("$mark  ${cand.display()}", 13.5f, color))
        }
        // Only answering candidates are sampled; warning on the full
        // list (incl. non-answering) confused the 2026-12-27 hunt.
        val sampled = if (probeStatus.isEmpty()) candidates.size else answering
        if (sampled > 8)
            candidatesView.addView(tv("⚠ $sampled מועמדים יידגמו — סבב הדגימה מתארך. עדיף לצמצם.", 13f, amber, bold = true))
    }

    private fun probeCandidates() {
        if (!requireConnected()) return
        if (candidates.isEmpty()) { toast("אין מועמדים לבדיקה"); return }
        scanStatusView.text = "בודק ${candidates.size} מועמדים…"
        val list = candidates
        Thread {
            for (cand in list) {
                if (mode == Mode.NONE) break
                val resp = query(cand.header, cand.command, 3000)
                val (cls, label) = PidUtil.classify(cand.command, resp)
                probeStatus[cand.id] = (cls == "POSITIVE") to label
                handler.post { renderCandidates() }
            }
            val ok = probeStatus.values.count { it.first }
            handler.post {
                scanStatusView.text = "נבדקו ${list.size}: $ok עונים, ${list.size - ok} לא עונים (מסומנים, לא ייכנסו להקלטה)"
                renderCandidates()
            }
        }.start()
    }

    private fun manualCandidateDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val h = input("כתובת מודול (ריק = 7DF)", ""); addInput(layout, h)
        val c = input("פקודה Hex (למשל 22B00A או 012F)", ""); addInput(layout, c)
        val f = input("נוסחה (אופציונלי, למשל A*100/255)", ""); addInput(layout, f)
        AlertDialog.Builder(this).setTitle("מועמד ידני").setView(layout)
            .setPositiveButton("הוסף") { _, _ ->
                val cand = Candidate(h.second.text.toString().trim().uppercase(),
                    c.second.text.toString().trim().uppercase().replace(" ", ""),
                    "ידני", f.second.text.toString().trim())
                val err = PidSafety.check(cand.command) ?: PidSafety.checkHeader(cand.header)
                if (err != null) toast(err)
                else setCandidates(candidates + cand)
            }
            .setNegativeButton("ביטול", null).show()
    }

    /** Module discovery + bounded DID scan, incremental save, ETA. */
    private fun autoScan() {
        if (!requireConnected() || scanning) return
        val header = scanModuleInput.text.toString().trim().uppercase()
        val start = scanStartInput.text.toString().trim().toIntOrNull(16)
        val end = scanEndInput.text.toString().trim().toIntOrNull(16)
        if (!header.matches(Regex("[0-9A-F]{3}")) || start == null || end == null ||
            end < start || end - start + 1 > 512) {
            toast("בדוק מודול וטווח DID — עד 512 כתובות לריצה אחת"); return
        }
        scanning = true; scanCancel = false
        val session = "scan-${System.currentTimeMillis()}"
        val total = end - start + 1
        Thread {
          try {
            // 1) modules
            val moduleRows = mutableListOf<ScanRow>()
            val answeringModules = mutableListOf<String>()
            for ((hdr, label) in PidUtil.modulePresets) {
                if (scanCancel || mode == Mode.NONE) break
                val resp = query(hdr, "3E00", 1800)
                val (cls, clsLabel) = PidUtil.classify("3E00", resp)
                if (cls == "POSITIVE" && hdr != "7DF") answeringModules += hdr
                moduleRows += ScanRow(0, System.currentTimeMillis(), hdr, "3E00", cls,
                    label, PidUtil.hexCompact(Elm.hexBytes(resp)), session)
                handler.post { scanStatusView.text = "מגלה מודולים… עונים: ${answeringModules.joinToString(", ").ifEmpty { "—" }}" }
            }
            store.saveScanResults(moduleRows, session)
            if (scanCancel) { handler.post { scanStatusView.text = "הסריקה בוטלה — מה שנמצא נשמר" }; return@Thread }
            // 2) DID scan with ETA + incremental save
            val found = mutableListOf<Candidate>()
            var batch = mutableListOf<ScanRow>()
            var positives = 0; var interesting = 0
            val t0 = System.currentTimeMillis()
            for ((idx, did) in (start..end).withIndex()) {
                if (scanCancel || mode == Mode.NONE) break
                val cmd = "22%04X".format(did)
                var resp = query(header, cmd, 1500)
                var (cls, label) = PidUtil.classify(cmd, resp)
                if (cls == "NRC78") {
                    Thread.sleep(350); resp = query(header, cmd, 2000)
                    val r = PidUtil.classify(cmd, resp); cls = r.first; label = r.second
                }
                val payload = PidUtil.payload(cmd, resp)
                batch += ScanRow(0, System.currentTimeMillis(), header, cmd, cls, label,
                    payload?.let { PidUtil.hexCompact(it) } ?: PidUtil.hexCompact(Elm.hexBytes(resp)),
                    session)
                if (batch.size >= 32) { store.saveScanResults(batch, session); batch = mutableListOf() }
                if (cls == "POSITIVE") { positives++; found += Candidate(header, cmd, "מסריקה") }
                else if (cls == "NRC33" || cls == "NRC22") {
                    interesting++; found += Candidate(header, cmd, "מסריקה — קיים אך חסום/מותנה")
                }
                if (idx % 8 == 0) {
                    val done = idx + 1
                    val etaSec = if (done > 0)
                        ((System.currentTimeMillis() - t0) * (total - done) / done / 1000) else 0
                    handler.post {
                        scanStatusView.text = "סורק $header… $done/$total · נמצאו $positives · עוד כ־$etaSec שנ׳"
                    }
                }
                Thread.sleep(25)
            }
            if (batch.isNotEmpty()) store.saveScanResults(batch, session)
            handler.post {
                scanStatusView.text = (if (scanCancel) "הסריקה בוטלה" else "הסריקה הסתיימה") +
                    " — $positives ענו, $interesting קיימים אך חסומים/מותנים. נשמר בסשן $session."
                if (found.isNotEmpty()) setCandidates(found)
            }
          } finally { scanning = false }
        }.start()
    }

    // ================= STEP 4: guided recording =================
    private lateinit var recordStatus: TextView
    private lateinit var recordInstruction: TextView
    private lateinit var recordPrimary: Button
    private lateinit var recordSecondary: Button

    private fun answeringCandidates(): List<Candidate> =
        candidates.filter { probeStatus[it.id]?.first == true }

    private fun startRecording() {
        if (!requireConnected()) return
        val cands = answeringCandidates()
        if (cands.isEmpty()) { toast("אין מועמדים שעונים"); return }
        exp.reset(); chosenRanked = 0; challenge = null; challengePassedKey = null
        synchronized(coverage) { coverage.clear() }
        cycleMsEma = 0.0
        goto(Step.RECORD)
        handler.post {
            exp.startBaseline(System.currentTimeMillis())
            phaseStartMs = System.currentTimeMillis()
            val gen = ++engineGen
            Thread {
                samplingLoop(cands, gen) { cand, payload, t0, _ ->
                    if (payload != null) exp.addSample(ExpSample(t0, cand.id, payload))
                    maybeStretchReady(cands)
                    handler.post { updateRecordUi() }
                }
            }.start()
            updateRecordUi()
        }
    }

    /** A stretch is ready when every answering candidate has enough
     *  samples in it, or after a bounded wait (slow candidates are
     *  reported in coverage, not silently dropped). */
    private fun maybeStretchReady(cands: List<Candidate>) {
        if (exp.phase != ExpPhase.BASELINE_A && exp.phase != ExpPhase.SAMPLE_B) return
        val now = System.currentTimeMillis()
        val inStretch = exp.samplesSnapshot().filter { it.tMs >= phaseStartMs }
        val enough = cands.all { c ->
            inStretch.count { it.candidateId == c.id } >= ExperimentAnalysis.MIN_SAMPLES_PER_SEGMENT
        }
        if (enough || now - phaseStartMs > 10_000) {
            if (exp.stretchReady()) handler.post { updateRecordUi() }
        }
    }

    private fun buildRecordStep() {
        val box = sectionBox()
        box.addView(tv("שלב 4 — הקלטה: ״$expName״", 17f, textMain, bold = true))
        recordInstruction = tv("", 16f, textMain, bold = true)
        box.addView(recordInstruction)
        recordStatus = tv("", 13.5f, textSub)
        box.addView(recordStatus)
        recordPrimary = button("", primary = true) { recordPrimaryAction() }
        box.addView(recordPrimary)
        recordSecondary = button("") { recordSecondaryAction() }
        box.addView(recordSecondary)
        if (mode == Mode.DEMO) {
            box.addView(button("הדגמה בלבד: החלף מצב מדומה (א׳/ב׳)") {
                DemoElm.doorOpen = !DemoElm.doorOpen
                toast("מצב מדומה: ${if (DemoElm.doorOpen) nameB else nameA}")
            })
        }
        box.addView(button("בטל ניסוי (איפוס מלא)") { cancelExperiment() })
        body.addView(box)
        updateRecordUi()
    }


    private fun updateRecordUi() {
        if (step != Step.RECORD || !::recordInstruction.isInitialized) return
        val samples = exp.samplesSnapshot().size
        recordStatus.text = "מחזורים שהושלמו: ${exp.cycles} · דגימות: $samples · ${coverageText()}"
        when (exp.phase) {
            ExpPhase.BASELINE_A -> {
                recordInstruction.text = "דוגם את ״$nameA״ — אל תיגע בכלום…"
                recordPrimary.text = "ממתין לדגימות בסיס…"; recordPrimary.isEnabled = false
                recordSecondary.visibility = View.GONE
            }
            ExpPhase.READY_TO_B -> {
                recordInstruction.text = "עכשיו: לחץ על הכפתור, ואז עבור ברכב ל״$nameB״."
                recordPrimary.text = "עובר ל״$nameB״ עכשיו"; recordPrimary.isEnabled = true
                if (exp.cycles >= 1) {
                    recordSecondary.text = "סיים ונתח (${exp.cycles} מחזורים)"
                    recordSecondary.visibility = View.VISIBLE
                } else recordSecondary.visibility = View.GONE
            }
            ExpPhase.TRANSITION_TO_B -> {
                recordInstruction.text = "עכשיו עבור ברכב ל״$nameB״. כשהתייצב, לחץ ״סיימתי״."
                recordPrimary.text = "סיימתי — אני ב״$nameB״"; recordPrimary.isEnabled = true
                recordSecondary.visibility = View.GONE
            }
            ExpPhase.SAMPLE_B -> {
                recordInstruction.text = "דוגם את ״$nameB״ — הישאר במצב הזה…"
                recordPrimary.text = "ממתין לדגימות…"; recordPrimary.isEnabled = false
                recordSecondary.visibility = View.GONE
            }
            ExpPhase.READY_TO_A -> {
                recordInstruction.text = "עכשיו: לחץ על הכפתור, ואז חזור ברכב ל״$nameA״."
                recordPrimary.text = "חוזר ל״$nameA״ עכשיו"; recordPrimary.isEnabled = true
                recordSecondary.visibility = View.GONE
            }
            ExpPhase.TRANSITION_TO_A -> {
                recordInstruction.text = "עכשיו חזור ברכב ל״$nameA״. כשהתייצב, לחץ ״סיימתי״."
                recordPrimary.text = "סיימתי — חזרתי ל״$nameA״"; recordPrimary.isEnabled = true
                recordSecondary.visibility = View.GONE
            }
            else -> {
                recordInstruction.text = "ההקלטה הסתיימה."
                recordPrimary.text = "לתוצאה"; recordPrimary.isEnabled = true
                recordSecondary.visibility = View.GONE
            }
        }
    }

    private fun recordPrimaryAction() {
        val now = System.currentTimeMillis()
        when (exp.phase) {
            ExpPhase.READY_TO_B, ExpPhase.READY_TO_A -> {
                if (exp.beginTransition(now)) updateRecordUi()
            }
            ExpPhase.TRANSITION_TO_B, ExpPhase.TRANSITION_TO_A -> {
                if (exp.endTransition(now)) { phaseStartMs = now; updateRecordUi() }
            }
            ExpPhase.DONE -> goto(Step.RESULT)
            else -> {}
        }
    }
    private fun recordSecondaryAction() {
        if (exp.cycles >= 1 && exp.finish(System.currentTimeMillis())) {
            engineGen++ // stop sampling engine
            analyzeAndShow()
        }
    }

    private fun cancelExperiment() {
        engineGen++; verifying = false; challenge = null; challengePassedKey = null
        exp.cancel(); chosenRanked = 0
        synchronized(coverage) { coverage.clear() }
        toast("הניסוי בוטל ואופס במלואו")
        goto(Step.SETUP)
    }

    private fun analyzeAndShow() {
        challenge = null; challengePassedKey = null
        goto(Step.RESULT)
        Thread {
            val ranked = ExperimentAnalysis.analyze(
                exp.samplesSnapshot(), exp.segmentsSnapshot(), nameA, nameB)
            exp.ranked = ranked
            chosenRanked = 0
            val resultText = buildString {
                append(ExperimentAnalysis.verdict(ranked)).append("\n")
                ranked.forEachIndexed { i, r ->
                    append("${i + 1}. ${r.candidateId} · ${r.whatHe} · ציון ${"%.2f".format(Locale.US, r.score)}\n   ${r.evidence}\n")
                }
            }
            val eventsJson = exp.events.joinToString(",", "[", "]") {
                "{\"t\":${it.tMs},\"label\":\"${jsonEsc(it.label)}\"}"
            }
            val samplesText = exp.samplesSnapshot().joinToString("\n") {
                "${it.tMs},${it.candidateId},${PidUtil.hexCompact(it.bytes)}"
            }
            try {
                store.saveExperiment(expName, behavior.name, eventsJson, samplesText, resultText)
            } catch (_: Exception) {}
            handler.post { if (step == Step.RESULT) renderStep() }
        }.start()
    }

    // ================= STEP 5: result =================
    private lateinit var verifyView: TextView

    private fun buildResultStep() {
        val box = sectionBox()
        box.addView(tv("שלב 5 — תוצאה: ״$expName״", 17f, textMain, bold = true))
        val ranked = exp.ranked
        box.addView(tv(ExperimentAnalysis.verdict(ranked), 15.5f, textMain, bold = true))
        if (ranked.isEmpty()) {
            box.addView(tv("מה אפשר לנסות: עוד מחזור אחד או שניים, מועמדים אחרים (סריקה רחבה יותר), או מודול אחר. שיתוף החבילה למטה מאפשר ניתוח חיצוני.",
                13.5f, textSub))
        } else {
            ranked.forEachIndexed { i, r ->
                val chosen = i == chosenRanked
                box.addView(button(
                    "${if (chosen) "●" else "○"} ${i + 1}. ${r.candidateId} · ${r.whatHe} · ציון ${"%.2f".format(Locale.US, r.score)}\n${r.evidence}",
                    primary = chosen) {
                    chosenRanked = i; challenge = null; challengePassedKey = null; renderStep()
                })
            }
            val top = ranked[chosenRanked.coerceIn(0, ranked.lastIndex)]
            box.addView(tv("ציון 0–1: יציבות בתוך מצב 40% + שינוי עם הפעולה 40% + חזרה בפעולה ההפוכה 20%.",
                12.5f, textSub))
            verifyView = tv("", 15f, accent, bold = true)
            box.addView(verifyView)
            val key = "${top.candidateId}|${top.byteIndex}|${top.bit}|${top.valueA}|${top.valueB}"
            val passed = challengePassedKey == key
            box.addView(tv(
                if (passed) "✓ מבחן האימות עבר — אפשר לשמור."
                else "שמירה נעולה עד מבחן אימות: האפליקציה תבקש סדר אקראי של מצבים, והאות חייב לעקוב אחרי כל בקשה. מונה שזז לבד לא יעבור את זה.",
                13.5f, if (passed) accent else amber, bold = true))
            if (!verifying) {
                box.addView(button("התחל מבחן אימות (4 בקשות אקראיות)", primary = true) {
                    startChallenge(top)
                })
            } else {
                val target = challenge?.currentTarget()
                val targetName = if (target == "B") nameB else nameA
                box.addView(tv("בקשה ${(challenge?.index ?: 0) + 1} מתוך ${challenge?.sequence?.size ?: 4}: עכשיו עבור ברכב ל״$targetName״, ואז לחץ ״עשיתי״.",
                    16f, textMain, bold = true))
                box.addView(button("עשיתי — בדוק את האות", primary = true) { confirmChallenge(top) })
                box.addView(button("בטל מבחן") { stopVerify() })
            }
            // Save as sensor with name + value mapping.
            val sensorName = input("שם החיישן", expName)
            addInput(box, sensorName)
            val mapA = input("משמעות ערך ${top.valueA} (למשל: $nameA)", nameA)
            val mapB = input("משמעות ערך ${top.valueB} (למשל: $nameB)", nameB)
            addInput(box, mapA); addInput(box, mapB)
            val unit = input("יחידה (לערך משתנה; ריק לדו־מצבי)", "")
            addInput(box, unit)
            val saveBtn = button("שמור כחיישן שלי", primary = true) {
                saveRankedAsSensor(top, sensorName.second.text.toString(),
                    mapA.second.text.toString(), mapB.second.text.toString(),
                    unit.second.text.toString())
            }
            saveBtn.isEnabled = challengePassedKey ==
                "${top.candidateId}|${top.byteIndex}|${top.bit}|${top.valueA}|${top.valueB}"
            box.addView(saveBtn)
        }
        box.addView(button("שתף חבילת ניתוח אחת") { sharePackage() })
        box.addView(button("ניסוי חדש (איפוס מלא)") { cancelExperiment() })
        box.addView(button("חזרה למועמדים") { stopVerify(); goto(Step.CANDIDATES) })
        body.addView(box)
    }

    private fun startChallenge(top: RankedSignal) {
        challenge = VerifyChallenge()
        challengePassedKey = null
        liveVerifyValue = null
        startVerify(top)
    }

    private fun confirmChallenge(top: RankedSignal) {
        val ch = challenge ?: return
        val v = liveVerifyValue
        if (v == null || System.currentTimeMillis() - liveVerifyAtMs > 3000) {
            toast("אין קריאה חיה טרייה מהאות — המתן רגע ונסה שוב"); return
        }
        val ok = ch.confirm(v, top.valueA, top.valueB)
        if (!ch.done) {
            toast(if (ok) "נכון ✓ ממשיכים" else "האות לא היה במצב שביקשתי ✗")
            renderStep(); return
        }
        stopVerify()
        if (ch.passed) {
            challengePassedKey = "${top.candidateId}|${top.byteIndex}|${top.bit}|${top.valueA}|${top.valueB}"
            toast("מבחן האימות עבר ✓ האות עוקב אחרי הפעולה")
        } else {
            toast("מבחן האימות נכשל (${ch.failures} טעויות) — זה כנראה מונה, לא המצב. נסה מועמד אחר")
        }
        renderStep()
    }

    private fun startVerify(top: RankedSignal) {
        if (!requireConnected()) return
        val cand = candidates.firstOrNull { it.id == top.candidateId }
            ?: Candidate(top.candidateId.substringBefore(":").let { if (it == "7DF") "" else it },
                top.candidateId.substringAfter(":"))
        verifying = true
        val gen = ++engineGen
        renderStep()
        Thread {
            samplingLoop(listOf(cand), gen, intervalMs = 300) { _, payload, _, _ ->
                val raw = payload?.let { Formula.eval(top.formula(), it) }
                liveVerifyValue = raw?.toInt()
                if (raw != null) liveVerifyAtMs = System.currentTimeMillis()
                handler.post {
                    if (::verifyView.isInitialized && verifying) {
                        // State hidden during the challenge: showing it
                        // would let a free-running counter be timed.
                        verifyView.text = if (raw == null)
                            "אות חי: אין תשובה כרגע" else "אות חי נדגם ✓ (המצב מוסתר עד הבדיקה)"
                    }
                }
            }
        }.start()
    }
    private fun stopVerify() {
        if (verifying) { verifying = false; engineGen++; if (step == Step.RESULT) renderStep() }
    }

    private fun saveRankedAsSensor(top: RankedSignal, name: String,
                                   mapA: String, mapB: String, unit: String) {
        if (challengePassedKey !=
            "${top.candidateId}|${top.byteIndex}|${top.bit}|${top.valueA}|${top.valueB}") {
            toast("שמירה רק אחרי מבחן אימות שעבר"); return
        }
        val cleanName = name.trim().ifEmpty { expName }
        val header = top.candidateId.substringBefore(":").let { if (it == "7DF") "" else it }
        val command = top.candidateId.substringAfter(":")
        // Changing value with two known points: linear calibration
        // formula from raw A/B to known A/B. Otherwise raw byte/bit,
        // with the mapping kept in the unit text so 0/1 reads as words.
        var formula = top.formula()
        var unitText = unit.trim()
        val ka = knownA; val kb = knownB
        if (behavior == BehaviorType.CHANGING && ka != null && kb != null &&
            top.valueB != top.valueA) {
            val scale = (kb - ka) / (top.valueB - top.valueA)
            val offset = ka - scale * top.valueA
            formula = "(${top.formula()})*${"%.6f".format(Locale.US, scale)}" +
                (if (offset >= 0) "+" else "") + "%.4f".format(Locale.US, offset)
        } else if (unitText.isEmpty() && (mapA.isNotBlank() || mapB.isNotBlank())) {
            unitText = "${top.valueA}=${mapA.trim()} · ${top.valueB}=${mapB.trim()}"
        }
        val err = PidSafety.check(command) ?: PidSafety.checkHeader(header)
        if (err != null) { toast(err); return }
        store.addCustomSensor(cleanName, header, command, formula, unitText)
        toast("החיישן ״$cleanName״ נשמר ויופיע במסך הראשי בזמן מעקב")
    }

    private fun jsonEsc(v: String): String = v
        .replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")

    /** One shareable package: summary + segments + ranked + samples. */
    private fun sharePackage() {
        Thread {
            val ranked = exp.ranked
            val text = buildString {
                append("OBD Companion — חבילת ניתוח חיפוש PID\n")
                append("חיפוש: $expName · התנהגות: ${behavior.labelHe} · $nameA / $nameB\n")
                append("מועמדים: ${candidates.joinToString(", ") { it.id }}\n")
                append("מחזורים: ${exp.cycles} · דגימות: ${exp.samplesSnapshot().size}\n\n")
                append(ExperimentAnalysis.verdict(ranked)).append("\n")
                ranked.forEachIndexed { i, r ->
                    append("${i + 1}. ${r.candidateId} ${r.whatHe} score=${"%.3f".format(Locale.US, r.score)} ${r.evidence}\n")
                }
                append("\nמקטעים (A/B ראיות, X מעבר מוחרג):\n")
                exp.segmentsSnapshot().forEach { append("${it.state} ${it.startMs}..${it.endMs}\n") }
                append("\nאירועים:\n")
                exp.events.forEach { append("${it.tMs} ${it.label}\n") }
                append("\nדגימות (זמן,מועמד,בייטים):\n")
                exp.samplesSnapshot().forEach {
                    append("${it.tMs},${it.candidateId},${PidUtil.hexCompact(it.bytes)}\n")
                }
            }
            handler.post { shareTextFile("obd-experiment-${stamp()}.txt", text, "text/plain") }
        }.start()
    }

    // ================= advanced (folded, not a tab) =================
    private var advancedOpen = false
    private lateinit var advancedBody: LinearLayout
    private lateinit var manualResult: TextView
    private lateinit var sensorsListView: LinearLayout
    private lateinit var logStatusView: TextView

    private fun advancedBox(): LinearLayout {
        val box = sectionBox()
        box.addView(button(if (advancedOpen) "סגור מתקדם" else "מתקדם: שאילתה ידנית · החיישנים שלי · לוג") {
            advancedOpen = !advancedOpen; renderStep()
        })
        if (!advancedOpen) return box
        advancedBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // Manual query (the old console, one shot; repeat sampling is
        // the recording/verify engine now).
        advancedBody.addView(tv("שאילתה ידנית (קריאה בלבד)", 15f, textMain, bold = true))
        val h = input("כתובת מודול (ריק = 7DF)", ""); addInput(advancedBody, h)
        val c = input("פקודה Hex (למשל 0917 או 22B002)", ""); addInput(advancedBody, c)
        val f = input("נוסחה (אופציונלי)", ""); addInput(advancedBody, f)
        manualResult = mono("")
        advancedBody.addView(button("שלח שאילתה", primary = true) {
            if (!requireConnected()) return@button
            val cand = Candidate(h.second.text.toString().trim().uppercase(),
                c.second.text.toString().trim().uppercase().replace(" ", ""),
                "ידני", f.second.text.toString().trim())
            val err = PidSafety.check(cand.command) ?: PidSafety.checkHeader(cand.header)
            if (err != null) { manualResult.text = "⛔ $err"; return@button }
            manualResult.text = "שולח…"
            Thread {
                val resp = query(cand.header, cand.command, 4000)
                val payload = PidUtil.payload(cand.command, resp)
                val (_, label) = PidUtil.classify(cand.command, resp)
                val value = payload?.let { Formula.eval(cand.formula, it) }
                handler.post {
                    manualResult.text = buildString {
                        append("${cand.header.ifEmpty { "7DF" }} ${cand.command} → $label\n")
                        append("גולמי: ${resp.replace("\r", " ").replace("\n", " ").trim()}\n")
                        if (payload != null) append("בייטים: ${PidUtil.hex(payload)}\n")
                        if (value != null) append("ערך: ${"%.3f".format(Locale.US, value)}\n")
                    }
                }
            }.start()
        })
        advancedBody.addView(manualResult)
        // My sensors
        advancedBody.addView(tv("החיישנים שלי", 15f, textMain, bold = true))
        sensorsListView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        advancedBody.addView(sensorsListView)
        refreshSensors()
        // Log
        advancedBody.addView(tv("לוג חיפוש", 15f, textMain, bold = true))
        val toggle = CheckBox(this).apply {
            text = "רישום לוג פעיל"; isChecked = ExplorerLog.enabled; setTextColor(textMain)
            setOnCheckedChangeListener { _, on ->
                ExplorerLog.setEnabled(this@ExplorerActivity, on); refreshLogStatus()
            }
        }
        advancedBody.addView(toggle)
        logStatusView = tv("", 13.5f, textSub)
        advancedBody.addView(logStatusView)
        refreshLogStatus()
        advancedBody.addView(hrow(
            rowButton("שתף קובץ לוג") {
                val file = ExplorerLog.file()
                if (file == null || !file.exists() || file.length() == 0L) toast("הלוג ריק")
                else shareFile(file, "text/plain")
            },
            rowButton("נקה לוג") { ExplorerLog.clear(); refreshLogStatus(); toast("הלוג נוקה") }
        ))
        box.addView(advancedBody)
        return box
    }

    private fun refreshLogStatus() {
        if (::logStatusView.isInitialized)
            logStatusView.text = "גודל לוג: ${ExplorerLog.sizeKb()}KB · " +
                if (ExplorerLog.enabled) "רישום פעיל" else "רישום כבוי"
    }

    private fun refreshSensors() {
        if (!::sensorsListView.isInitialized) return
        sensorsListView.removeAllViews()
        val sensors = store.customSensors()
        if (sensors.isEmpty()) {
            sensorsListView.addView(tv("עדיין אין חיישנים שמורים. מצא אות בניסוי ושמור אותו מהתוצאה.", 13.5f, textSub))
            return
        }
        for (sensor in sensors) {
            val live = LiveState.customValues[sensor.id.toString()]
            sensorsListView.addView(tv("${sensor.name}${live?.let { "  ·  $it" } ?: ""}",
                14.5f, textMain, bold = true))
            sensorsListView.addView(mono("${sensor.header.ifEmpty { "7DF" }} ${sensor.command}   ${sensor.formula} ${sensor.unit}"))
            sensorsListView.addView(button("מחק חיישן: ${sensor.name}") {
                AlertDialog.Builder(this).setTitle("למחוק את החיישן?")
                    .setMessage(sensor.name)
                    .setPositiveButton("מחק") { _, _ -> store.deleteCustomSensor(sensor.id); refreshSensors() }
                    .setNegativeButton("ביטול", null).show()
            })
        }
    }

    // ---------- sharing helpers ----------
    private fun stamp(): String = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())

    private fun shareTextFile(name: String, content: String, mime: String) {
        try {
            val dir = File(cacheDir, "shared").apply { mkdirs() }
            val f = File(dir, name); f.writeText(content); shareFile(f, mime)
        } catch (e: Exception) { toast("הייצוא נכשל: ${e.message}") }
    }

    private fun shareFile(f: File, mime: String) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, f.name)
                clipData = ClipData.newUri(contentResolver, f.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "שיתוף ${f.name}").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (e: Exception) { toast("השיתוף נכשל: ${e.message}") }
    }
}

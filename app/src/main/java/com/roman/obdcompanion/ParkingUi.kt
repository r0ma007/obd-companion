package com.roman.obdcompanion

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.osmdroid.config.Configuration as OsmConfig
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Overlay
import org.osmdroid.views.overlay.Polyline
import org.osmdroid.views.overlay.Polygon
import org.osmdroid.util.BoundingBox
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

/**
 * "חניה" tab (v1.4): active parking card with live timer, OSM map,
 * compass arrow + distance to the car, manual "חניתי פה", history.
 * Current-location updates run only while this tab is visible.
 */
class ParkingTab(private val activity: AppCompatActivity) : SensorEventListener, LocationListener {
    private val store = ParkingStore(activity)
    private val handler = Handler(Looper.getMainLooper())
    private val night get() = (activity.resources.configuration.uiMode and
        Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val bg get() = if (night) Color.parseColor("#10181A") else Color.parseColor("#F2F6F6")
    private val cardBg get() = if (night) Color.parseColor("#1B2629") else Color.WHITE
    private val textMain get() = if (night) Color.parseColor("#E8F0F0") else Color.parseColor("#14323A")
    private val textSub get() = if (night) Color.parseColor("#B4CCCF") else Color.parseColor("#47636A")
    private val teal = Color.parseColor("#0E6E6E")
    /** Accent text, WCAG AA in both modes (see MainActivity). */
    private val accent get() = if (night) Color.parseColor("#5EEAD4") else Color.parseColor("#0A5C5C")
    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, radius: Int = 18): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun tv(text: String, size: Float, color: Int, bold: Boolean = false) =
        TextView(activity).apply {
            this.text = text; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
    private fun button(text: String, primary: Boolean = false, onClick: () -> Unit) =
        Button(activity).apply {
            this.text = text; isAllCaps = false; textSize = 15f; minHeight = dp(50)
            background = rounded(if (primary) teal else cardBg, 14)
            setTextColor(if (primary) Color.WHITE else accent)
            // Icons are dark teal: invisible on primary teal / dark cards.
            post { compoundDrawablesRelative.filterNotNull()
                .forEach { it.setTint(if (primary) Color.WHITE else accent) } }
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        }

    private lateinit var activeView: TextView
    private lateinit var timerView: TextView
    private lateinit var arrowView: TextView
    private lateinit var distanceView: TextView
    private lateinit var historyBox: LinearLayout
    private lateinit var map: MapView
    private var selectedId: Long? = null
    private var currentLoc: Location? = null
    // v1.7.2: smoothed displayed "me" point (marker/cone/line/nav
    // anchor); currentLoc stays the raw accepted fix for distance.
    private var displayLat: Double? = null
    private var displayLon: Double? = null
    private var lastDisplayAtMs = 0L
    private var headingDeg: Double? = null
    private var visible = false
    private var lastHistorySignature = ""
    private lateinit var parkBtn: Button
    private lateinit var navBtn: Button
    private lateinit var endBtn: Button
    private lateinit var editBtn: Button
    private lateinit var reminderBtn: Button
    private lateinit var historyToggle: Button
    private lateinit var historySection: LinearLayout
    /** v1.7.0: navigation view (me anchored bottom-center, heading
     * up) is the default; overview frames both markers north-up. */
    private var navMode = true
    private var autoFrame = true
    private var pendingOutlier: Fix? = null
    private lateinit var edgeArrowView: TextView
    private lateinit var navModeBtn: Button
    private lateinit var overviewBtn: Button
    private var smoothedHeading: Double? = null
    private var lastFramedKey = ""
    // v1.6.1: persistent overlays, created once and updated in place;
    // heading updates come from the sensor, not the 1 s tick.
    private lateinit var northBadge: TextView
    private lateinit var compassHint: TextView
    private lateinit var accuracyPoly: Polygon
    private lateinit var conePoly: Polygon
    private lateinit var linePoly: Polyline
    private lateinit var carMarker: Marker
    private lateinit var meMarker: Marker
    private var lastHeadingAtMs = 0L
    private var lastSensorDrawMs = 0L
    private var useGpsHeading = false
    private var lastBearingDeg: Double? = null
    private var lastDistM: Double? = null
    private var built = false
    private var lastMapDrawMs = 0L
    private var lastDrawnHeading: Double? = null

    val view: View by lazy { build().also { built = true } }

    private fun build(): View {
        OsmConfig.getInstance().userAgentValue = activity.packageName
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(28))
            setBackgroundColor(bg)
        }
        root.addView(tv("חניה", 26f, textMain, bold = true))
        root.addView(tv("מיקום הרכב, מונה חניה בתשלום והיסטוריה — הכול נשמר רק בטלפון",
            14f, textSub))

        // Map first (v1.6.1, Roman: map and arrow at the top), with a
        // north badge that rotates with the map.
        map = MapView(activity).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            controller.setZoom(17.0)
        }
        createOverlays()
        northBadge = tv("⬆ צפון", 13f, textMain, bold = true).apply {
            background = rounded(cardBg, 10)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            contentDescription = "חיווי צפון"
        }
        val mapHeight = (activity.resources.displayMetrics.heightPixels * 0.42f).toInt()
            .coerceIn(dp(280), dp(460))
        edgeArrowView = tv("⬆", 30f, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER
            background = rounded(teal, 14)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            visibility = View.GONE
            contentDescription = "הרכב מחוץ למפה, חץ לכיוונו"
        }
        root.addView(FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(-1, mapHeight).apply { topMargin = dp(12) }
            addView(map, FrameLayout.LayoutParams(-1, -1))
            addView(northBadge, FrameLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.TOP or Gravity.START
                marginStart = dp(8); topMargin = dp(8)
            })
            addView(edgeArrowView, FrameLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.TOP or Gravity.START
            })
        })
        val attrRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        attrRow.addView(tv("מפה © OpenStreetMap", 11f, textSub).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        compassHint = tv("דיוק מצפן נמוך — כייל במעגל שמינייה", 11f, accent).apply {
            visibility = View.GONE
        }
        attrRow.addView(compassHint)
        root.addView(attrRow)

        // Distance + direction right under the map, large and readable.
        val arrowRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) }
        }
        arrowView = tv("⬆", 44f, accent, bold = true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(72))
        }
        arrowRow.addView(arrowView)
        distanceView = tv("בחר חניה כדי לראות כיוון ומרחק", 19f, textMain, bold = true)
        arrowRow.addView(distanceView)
        root.addView(arrowRow)

        val mapRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        navModeBtn = button("ניווט") {
            navMode = true; lastFramedKey = ""; updateModeButtons(); refresh()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6); topMargin = dp(8) }
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_center, 0, 0, 0)
            compoundDrawablePadding = dp(8)
            contentDescription = "תצוגת ניווט: אני בתחתית המפה, כיוון מבט למעלה"
        }
        mapRow.addView(navModeBtn)
        overviewBtn = button("סקירה") {
            navMode = false; autoFrame = true; lastFramedKey = ""
            map.mapOrientation = 0f
            updateModeButtons(); refresh()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6); topMargin = dp(8) }
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_compass, 0, 0, 0)
            compoundDrawablePadding = dp(8)
            contentDescription = "תצוגת סקירה: אני והרכב במפה, צפון למעלה"
        }
        mapRow.addView(overviewBtn)
        root.addView(mapRow)
        updateModeButtons()

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; background = rounded(cardBg)
            setPadding(dp(16), dp(14), dp(16), dp(14)); elevation = dp(2).toFloat()
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        activeView = tv("עוד לא נשמרה חניה", 17f, textMain, bold = true)
        card.addView(activeView)
        timerView = tv("", 30f, accent, bold = true)
        card.addView(timerView)
        root.addView(card)

        parkBtn = button("חניתי פה", primary = true) { manualPark() }.apply {
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_pin, 0, 0, 0)
            compoundDrawablePadding = dp(8); contentDescription = "חניתי פה, שמירת מיקום חניה"
        }
        root.addView(parkBtn)
        val row1 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        navBtn = button("ניווט לרכב", primary = true) { navigate() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6); topMargin = dp(8) }
        }
        row1.addView(navBtn)
        endBtn = button("סיימתי חניה") { endParking() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6); topMargin = dp(8) }
        }
        row1.addView(endBtn)
        root.addView(row1)
        val row2 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        editBtn = button("עריכת חניה") { editActive() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6); topMargin = dp(8) }
        }
        row2.addView(editBtn)
        reminderBtn = button("תזכורת") { reminderDialog() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6); topMargin = dp(8) }
        }
        row2.addView(reminderBtn)
        root.addView(row2)

        historyToggle = button("היסטוריית חניות") {
            historySection.visibility =
                if (historySection.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            historyToggle.text = if (historySection.visibility == View.VISIBLE)
                "הסתר היסטוריית חניות" else "היסטוריית חניות"
        }
        root.addView(historyToggle)
        historySection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
        }
        root.addView(historySection)
        historyBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        historySection.addView(historyBox)
        historySection.addView(button("מחק את כל ההיסטוריה") {
            AlertDialog.Builder(activity).setTitle("למחוק את כל היסטוריית החניות?")
                .setMessage("החניה הפעילה תישאר. המחיקה סופית.")
                .setPositiveButton("מחק") { _, _ ->
                    val active = store.active()
                    store.deleteAll()
                    active?.let { store.save(it) }
                    refresh(forceHistory = true)
                }.setNegativeButton("ביטול", null).show()
        })
        return ScrollView(activity).apply { setBackgroundColor(bg); addView(root) }
    }

    private fun updateModeButtons() {
        if (!::navModeBtn.isInitialized) return
        navModeBtn.text = if (navMode) "● ניווט" else "ניווט"
        overviewBtn.text = if (!navMode) "● סקירה" else "סקירה"
    }

    /**
     * Persistent overlays (v1.6.1): created once, updated in place.
     * "אני" is a blue dot with a white ring and a permanent label,
     * the car an orange P with its own label — different colors and
     * shapes, labels always visible, not only on tap. A translucent
     * cone shows which way the phone faces.
     */
    private fun createOverlays() {
        accuracyPoly = Polygon(map).apply {
            fillPaint.color = Color.argb(40, 14, 110, 110)
            outlinePaint.color = teal; outlinePaint.strokeWidth = 2f
            isEnabled = false
        }
        conePoly = Polygon(map).apply {
            fillPaint.color = Color.argb(70, 26, 115, 232)
            outlinePaint.color = Color.argb(0, 0, 0, 0); outlinePaint.strokeWidth = 0f
            isEnabled = false
        }
        linePoly = Polyline(map).apply {
            outlinePaint.color = teal; outlinePaint.strokeWidth = 6f
            isEnabled = false
        }
        carMarker = Marker(map).apply {
            title = "הרכב"; icon = markerIcon(car = true)
            setAnchor(Marker.ANCHOR_CENTER, 0.36f); isEnabled = false
        }
        meMarker = Marker(map).apply {
            title = "אני"; icon = markerIcon(car = false)
            setAnchor(Marker.ANCHOR_CENTER, 0.36f); isEnabled = false
        }
        // v1.6.2 crash hardening: empty overlays are NOT added to the
        // map. They join only once they have valid points/position
        // (setOverlay), and leave when hidden, so osmdroid never
        // draws/taps a marker without position or a polygon without
        // points when entering the tab with no saved/current fix.
    }

    /** Add/remove an overlay instead of toggling isEnabled on an empty one. */
    private fun setOverlay(overlay: Overlay, show: Boolean) {
        if (!::map.isInitialized) return
        overlay.isEnabled = show
        if (show) { if (!map.overlays.contains(overlay)) map.overlays.add(overlay) }
        else map.overlays.remove(overlay)
    }

    private fun markerIcon(car: Boolean): BitmapDrawable {
        val w = dp(76); val h = dp(92); val cx = w / 2f; val cy = dp(33).toFloat()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        if (car) {
            paint.color = Color.parseColor("#E8710A")
            canvas.drawRoundRect(RectF(cx - dp(17), cy - dp(17), cx + dp(17), cy + dp(17)),
                dp(8).toFloat(), dp(8).toFloat(), paint)
            paint.color = Color.WHITE; paint.textAlign = Paint.Align.CENTER
            paint.textSize = dp(24).toFloat(); paint.typeface = Typeface.DEFAULT_BOLD
            canvas.drawText("P", cx, cy + dp(9), paint)
        } else {
            paint.color = Color.WHITE
            canvas.drawCircle(cx, cy, dp(16).toFloat(), paint)
            paint.color = Color.parseColor("#1A73E8")
            canvas.drawCircle(cx, cy, dp(12).toFloat(), paint)
        }
        // Permanent label with a halo so it reads over any tile.
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = dp(15).toFloat(); paint.typeface = Typeface.DEFAULT_BOLD
        val label = if (car) "הרכב" else "אני"
        val ly = cy + dp(38)
        paint.color = Color.WHITE; paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(4).toFloat()
        canvas.drawText(label, cx, ly, paint)
        paint.style = Paint.Style.FILL; paint.color = Color.parseColor("#14323A")
        canvas.drawText(label, cx, ly, paint)
        return BitmapDrawable(activity.resources, bmp)
    }

    /** Facing cone: a 50-degree sector, ~35 m, around "אני". */
    private fun conePoints(center: GeoPoint, heading: Double): List<GeoPoint> {
        val pts = mutableListOf(center)
        var a = heading - 25.0
        while (a <= heading + 25.0) {
            val rad = Math.toRadians(a)
            val dLat = 35.0 * cos(rad) / 111_320.0
            val dLon = 35.0 * sin(rad) / (111_320.0 * cos(Math.toRadians(center.latitude)))
            pts.add(GeoPoint(center.latitude + dLat, center.longitude + dLon))
            a += 5.0
        }
        return pts
    }

    // ---------------- lifecycle ----------------
    fun onShow() {
        if (visible || !built) return
        visible = true
        try { map.onResume() } catch (e: Exception) {
            AppLog.log("Parking map onResume failed: ${e.javaClass.simpleName}: ${e.message}")
        }
        try { startSensors() } catch (e: Exception) {
            AppLog.log("Parking startSensors failed: ${e.javaClass.simpleName}: ${e.message}")
        }
        handler.removeCallbacks(tick); handler.post(tick)
        refresh(forceHistory = true)
    }
    fun onHide() {
        if (!visible || !built) return
        visible = false
        currentLoc = null
        displayLat = null; displayLon = null; lastDisplayAtMs = 0L
        pendingOutlier = null
        lastHeadingAtMs = 0L
        handler.removeCallbacks(tick)
        stopSensors()
        try { map.onPause() } catch (_: Exception) {}
    }
    private val tick = object : Runnable {
        override fun run() { if (visible) { refresh(); handler.postDelayed(this, 1000) } }
    }

    @SuppressLint("MissingPermission")
    private fun startSensors() {
        stopSensors() // repeated tab switches must not double-register
        val sm = activity.getSystemService(SensorManager::class.java)
        sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
            sm.registerListener(this, it, 20_000) // ~50 Hz raw, throttled below
        }
        if (ParkingManager.hasLocationPermission(activity)) {
            val lm = activity.getSystemService(LocationManager::class.java) ?: return
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                try {
                    if (lm.isProviderEnabled(p)) lm.requestLocationUpdates(p,
                        if (p == LocationManager.GPS_PROVIDER) 1000L else 5000L, 1f, this)
                } catch (_: Exception) {}
            }
            // Seed from last-known through the same jump filter,
            // GPS first so a coarse network seed cannot win.
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                try {
                    lm.getLastKnownLocation(p)?.let {
                        if (currentLoc == null &&
                            System.currentTimeMillis() - it.time < 2 * 60_000L)
                            onLocationChanged(it)
                    }
                } catch (_: Exception) {}
            }
        }
    }
    private fun stopSensors() {
        try { activity.getSystemService(SensorManager::class.java)?.unregisterListener(this) } catch (_: Exception) {}
        try { activity.getSystemService(LocationManager::class.java)?.removeUpdates(this) } catch (_: Exception) {}
    }
    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR || !visible || !built) return
        if (event.values == null || event.values.size < 3) return
        val now = System.currentTimeMillis()
        if (now - lastSensorDrawMs < 50) return // at most 20 heading updates/s
        lastSensorDrawMs = now
        val r = FloatArray(9); val o = FloatArray(3)
        SensorManager.getRotationMatrixFromVector(r, event.values)
        SensorManager.getOrientation(r, o)
        headingDeg = (Math.toDegrees(o[0].toDouble()) + 360.0) % 360.0
        updateHeading(now)
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (::compassHint.isInitialized)
            compassHint.visibility =
                if (accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW) View.VISIBLE else View.GONE
    }
    override fun onLocationChanged(loc: Location) {
        if (!UiLogic.validLatLon(loc.latitude, loc.longitude)) return
        // v1.7.0 jump filter: a coarse network fix must not teleport
        // "אני" for a fraction of a second (Roman, walking back).
        val cand = Fix(loc.latitude, loc.longitude,
            if (loc.hasAccuracy()) loc.accuracy else 999f, loc.time, loc.provider ?: "")
        val cur = currentLoc?.let {
            Fix(it.latitude, it.longitude,
                if (it.hasAccuracy()) it.accuracy else 999f, it.time, it.provider ?: "")
        }
        when (ParkingLogic.acceptMeFix(cur, cand, pendingOutlier, System.currentTimeMillis())) {
            ParkingLogic.MeDecision.ACCEPT -> {
                currentLoc = loc; pendingOutlier = null
                val nowMs = System.currentTimeMillis()
                val dt = if (lastDisplayAtMs > 0) nowMs - lastDisplayAtMs else 1000L
                lastDisplayAtMs = nowMs
                val smoothed = UiLogic.smoothDisplayPoint(
                    displayLat, displayLon, loc.latitude, loc.longitude, dt)
                displayLat = smoothed.first; displayLon = smoothed.second
            }
            ParkingLogic.MeDecision.HOLD_OUTLIER -> { pendingOutlier = cand; return }
            ParkingLogic.MeDecision.REJECT -> return
        }
        if (visible && built) { updateHeading(System.currentTimeMillis()); renderMapAndArrow() }
    }

    /**
     * One clear heading source with hysteresis: GPS course only in a
     * steady walk (on above 1.5 m/s, off below 0.8 m/s), compass
     * otherwise. Smoothing is time-based, so a 90-degree turn
     * settles in about a second at any sample rate (v1.6.1; before,
     * the map redrew once a second and took ~8 s).
     */
    private fun updateHeading(nowMs: Long) {
        val cur = currentLoc
        val speed = cur?.speed ?: 0f
        if (cur != null && cur.hasBearing()) {
            if (speed > 1.5f) useGpsHeading = true
            else if (speed < 0.8f) useGpsHeading = false
        } else useGpsHeading = false
        val raw = if (useGpsHeading && cur != null) cur.bearing.toDouble() else headingDeg
            ?: return
        val dt = if (lastHeadingAtMs > 0) nowMs - lastHeadingAtMs else 50L
        lastHeadingAtMs = nowMs
        smoothedHeading = UiLogic.smoothHeadingTimed(smoothedHeading, raw, dt)
        applyHeading()
    }

    /**
     * Rotate map, north badge, cone and arrow from the smoothed
     * heading. In navigation view the map also recenters so "אני"
     * stays anchored bottom-center and the world turns around it
     * (v1.7.0); overview is north-up and does not recenter.
     */
    private fun applyHeading() {
        if (!::map.isInitialized) return
        map.mapOrientation = UiLogic.mapRotationDeg(
            smoothedHeading, currentLoc?.speed ?: 0f, navMode)
        if (::northBadge.isInitialized) northBadge.rotation = map.mapOrientation
        val cur = currentLoc
        if (cur != null && smoothedHeading != null && ::conePoly.isInitialized &&
            UiLogic.validLatLon(cur.latitude, cur.longitude)) {
            conePoly.points = conePoints(displayPoint() ?: GeoPoint(cur.latitude, cur.longitude), smoothedHeading!!)
            setOverlay(conePoly, true)
        } else if (::conePoly.isInitialized) setOverlay(conePoly, false)
        val bearing = lastBearingDeg; val dist = lastDistM
        if (bearing != null && dist != null && dist >= 20 && smoothedHeading != null
            && ::arrowView.isInitialized) {
            arrowView.text = "⬆"
            arrowView.rotation = ParkingLogic.arrowRotationDeg(bearing, smoothedHeading!!)
        }
        // v1.6.2: a full map redraw at 20 Hz is heavy; redraw at most
        // every 100 ms and only when the heading actually moved.
        // v1.7.1: 2-degree dead band (was 0.5) so compass noise does
        // not tremble the whole rotating map; v1.7.2: 3 degrees,
        // still jumpy while rotating (Roman).
        val now = System.currentTimeMillis()
        val h = smoothedHeading
        val moved = h == null || lastDrawnHeading == null ||
            UiLogic.headingDeltaDeg(lastDrawnHeading!!, h) >= 3.0
        if (moved && now - lastMapDrawMs >= 100) {
            lastMapDrawMs = now; lastDrawnHeading = h
            if (navMode) centerNavMap()
            updateEdgeArrow()
            map.invalidate()
        }
    }

    /** Smoothed displayed point, falling back to the raw fix. */
    private fun displayPoint(): GeoPoint? {
        val lat = displayLat; val lon = displayLon
        if (lat != null && lon != null && UiLogic.validLatLon(lat, lon))
            return GeoPoint(lat, lon)
        return currentLoc?.let { GeoPoint(it.latitude, it.longitude) }
    }

    /**
     * Navigation view framing: zoom keeps the car on screen until
     * the clamp, center sits ahead of "אני" so the marker anchors
     * bottom-center. Guarded like all map work (v1.6.2): only with
     * a laid-out map and valid coordinates, errors logged.
     */
    private fun centerNavMap() {
        val cur = currentLoc ?: return
        val anchor = displayPoint() ?: return
        if (!navMode || map.width <= 0 || map.height <= 0) return
        if (!UiLogic.validLatLon(cur.latitude, cur.longitude)) return
        try {
            val dist = lastDistM ?: 0.0
            val zoom = ParkingLogic.navZoom(dist, map.height, anchor.latitude)
            if (kotlin.math.abs(map.zoomLevelDouble - zoom) >= 0.5)
                map.controller.setZoom(zoom)
            val heading = smoothedHeading ?: 0.0
            val offsetM = ParkingLogic.navCenterOffsetM(
                map.height, anchor.latitude, map.zoomLevelDouble)
            val rad = Math.toRadians(heading)
            val centerLat = anchor.latitude + offsetM * cos(rad) / 111_320.0
            val centerLon = anchor.longitude + offsetM * sin(rad) /
                (111_320.0 * cos(Math.toRadians(anchor.latitude)))
            if (UiLogic.validLatLon(centerLat, centerLon))
                map.controller.setCenter(GeoPoint(centerLat, centerLon))
        } catch (e: Exception) {
            AppLog.log("Parking nav center failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * Edge arrow (v1.7.0): when the car is off the navigation map,
     * an arrow at the map edge points toward it with the distance —
     * at the bottom with "מאחוריך" when facing away from the car.
     */
    private fun updateEdgeArrow() {
        if (!::edgeArrowView.isInitialized) return
        val cur = currentLoc; val bearing = lastBearingDeg; val dist = lastDistM
        val heading = smoothedHeading
        if (!navMode || cur == null || bearing == null || dist == null ||
            heading == null || dist < 20 || map.width <= 0 || map.height <= 0) {
            edgeArrowView.visibility = View.GONE
            return
        }
        val rel = bearing - heading
        val edge = ParkingLogic.edgeArrow(rel, dist, map.width, map.height,
            cur.latitude, map.zoomLevelDouble, dp(44).toDouble())
        if (!edge.offScreen) { edgeArrowView.visibility = View.GONE; return }
        // Arrow glyph by octant, pill itself unrotated so the
        // distance text stays readable even when the car is behind.
        val relDeg = ((rel % 360.0) + 360.0) % 360.0
        val glyph = listOf("⬆", "↗", "➡", "↘", "⬇", "↙", "⬅", "↖")[
            (((relDeg + 22.5) % 360.0) / 45.0).toInt() % 8]
        edgeArrowView.text = "$glyph ${ParkingLogic.formatDistance(dist)}" +
            if (edge.behind) " · מאחוריך" else ""
        edgeArrowView.rotation = 0f
        edgeArrowView.visibility = View.VISIBLE
        edgeArrowView.post {
            val lp = edgeArrowView.layoutParams as? FrameLayout.LayoutParams
                ?: return@post
            lp.leftMargin = (edge.xPx - edgeArrowView.width / 2).toInt()
                .coerceIn(0, (map.width - edgeArrowView.width).coerceAtLeast(0))
            lp.topMargin = (edge.yPx - edgeArrowView.height / 2).toInt()
                .coerceIn(0, (map.height - edgeArrowView.height).coerceAtLeast(0))
            edgeArrowView.layoutParams = lp
        }
    }
    @Deprecated("deprecated in API 29") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
    override fun onProviderEnabled(p: String) {}
    override fun onProviderDisabled(p: String) {}

    // ---------------- actions ----------------
    fun manualPark() {
        if (!ParkingManager.hasLocationPermission(activity)) { explainPermission(); return }
        Toast.makeText(activity, "מחפש מיקום…", Toast.LENGTH_SHORT).show()
        ParkingManager.capture(activity, "manual", System.currentTimeMillis()) { rec ->
            Toast.makeText(activity,
                if (rec.lat != null) "החניה נשמרה (דיוק ±${rec.accuracyM?.toInt() ?: "?"} מ׳)"
                else "החניה נשמרה בלי מיקום — ה־GPS לא זמין",
                Toast.LENGTH_LONG).show()
            selectedId = rec.id
            if (!activity.isFinishing && !activity.isDestroyed && visible) {
                refresh(forceHistory = true)
                editActive()
            }
        }
    }

    fun explainPermission() {
        AlertDialog.Builder(activity).setTitle("הרשאת מיקום לחניה")
            .setMessage("כדי לזכור איפה חנית, האפליקציה צריכה מיקום מדויק ברגע החניה בלבד — " +
                "בניתוק מהרכב או בלחיצה על ״חניתי פה״. אין מעקב מיקום בזמן נסיעה, " +
                "והמיקום נשמר רק בטלפון. כתובת נטענת משירות המיקום של המכשיר ואריחי מפה מ־OpenStreetMap.")
            .setPositiveButton("אשר מיקום") { _, _ ->
                ActivityCompat.requestPermissions(activity,
                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION), 7)
            }.setNegativeButton("לא עכשיו", null).show()
    }

    private fun endParking() {
        val ended = ParkingManager.endActive(activity)
        if (ended == null) Toast.makeText(activity, "אין חניה פעילה", Toast.LENGTH_SHORT).show()
        else Toast.makeText(activity,
            "החניה הסתיימה · ${ParkingLogic.formatElapsed(ended.elapsedMs(System.currentTimeMillis()))}",
            Toast.LENGTH_LONG).show()
        refresh(forceHistory = true)
    }

    private fun selected(): ParkingRecord? {
        val all = store.all()
        return all.firstOrNull { it.id == selectedId } ?: store.active() ?: all.firstOrNull()
    }

    private fun navigate() {
        val rec = selected()
        if (rec?.lat == null || rec.lon == null || !UiLogic.validLatLon(rec.lat!!, rec.lon!!)) {
            Toast.makeText(activity, "אין מיקום שמור לחניה זו", Toast.LENGTH_LONG).show(); return
        }
        val dest = "${rec.lat},${rec.lon}"
        val gmaps = Intent(Intent.ACTION_VIEW,
            Uri.parse("google.navigation:q=$dest&mode=w"))
            .setPackage("com.google.android.apps.maps")
        try { activity.startActivity(gmaps) } catch (_: Exception) {
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("geo:$dest?q=$dest(הרכב)")))
            } catch (_: Exception) {
                Toast.makeText(activity, "לא נמצאה אפליקציית ניווט", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun editActive() {
        val rec = store.active()
        if (rec == null) {
            Toast.makeText(activity, "אין חניה פעילה לעריכה", Toast.LENGTH_SHORT).show(); return
        }
        val timeFmt = SimpleDateFormat("HH:mm", Locale("he"))
        val startInput = EditText(activity).apply {
            setText(timeFmt.format(Date(rec.startedAtMs)))
            inputType = InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME
            setTextColor(textMain)
        }
        val paidCheck = CheckBox(activity).apply {
            text = "חניה בתשלום"; isChecked = rec.paid == PaidState.PAID; setTextColor(textMain)
        }
        val tariffInput = EditText(activity).apply {
            setText((rec.hourlyRate ?: store.lastTariff)?.let { trimNum(it) } ?: "")
            hint = "תעריף לשעה (₪, אופציונלי)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(textMain)
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(tv("שעת התחלה (HH:mm)", 13f, textSub, bold = true)); addView(startInput)
            addView(paidCheck)
            addView(tv("תעריף לשעה", 13f, textSub, bold = true)); addView(tariffInput)
        }
        AlertDialog.Builder(activity).setTitle("עריכת חניה")
            .setView(ScrollView(activity).apply { addView(box) })
            .setPositiveButton("שמור") { _, _ ->
                parseTimeOnDate(startInput.text.toString(), rec.startedAtMs)?.let {
                    if (it <= System.currentTimeMillis()) rec.startedAtMs = it
                    else Toast.makeText(activity, "שעת התחלה בעתיד — לא נשמרה", Toast.LENGTH_LONG).show()
                }
                rec.paid = if (paidCheck.isChecked) PaidState.PAID else PaidState.FREE
                rec.hourlyRate = tariffInput.text.toString().toDoubleOrNull()?.takeIf { it > 0 }
                rec.hourlyRate?.let { store.lastTariff = it }
                store.save(rec)
                ParkingManager.updatePaidNotification(activity)
                refresh(forceHistory = true)
            }.setNegativeButton("ביטול", null).show()
    }

    private fun reminderDialog() {
        val rec = store.active()
        if (rec == null) {
            Toast.makeText(activity, "אין חניה פעילה", Toast.LENGTH_SHORT).show(); return
        }
        val options = arrayOf("בעוד שעה", "בעוד שעתיים", "בעוד 3 שעות",
            "עד שעה מסוימת…", "בטל תזכורת")
        AlertDialog.Builder(activity).setTitle("תזכורת חניה")
            .setItems(options) { _, which ->
                when (which) {
                    0, 1, 2 -> {
                        val at = System.currentTimeMillis() + (which + 1) * 60 * 60_000L
                        ParkingManager.setReminder(activity, at)
                        Toast.makeText(activity, "תזכורת נקבעה", Toast.LENGTH_SHORT).show()
                    }
                    3 -> {
                        val input = EditText(activity).apply {
                            hint = "HH:mm"; setTextColor(textMain)
                            inputType = InputType.TYPE_CLASS_DATETIME or
                                InputType.TYPE_DATETIME_VARIATION_TIME
                        }
                        AlertDialog.Builder(activity).setTitle("תזכורת עד שעה")
                            .setView(input)
                            .setPositiveButton("קבע") { _, _ ->
                                var at = parseTodayTime(input.text.toString())
                                if (at != null && at <= System.currentTimeMillis())
                                    at += 24 * 60 * 60_000L
                                if (at != null) {
                                    ParkingManager.setReminder(activity, at)
                                    Toast.makeText(activity, "תזכורת נקבעה", Toast.LENGTH_SHORT).show()
                                }
                            }.setNegativeButton("ביטול", null).show()
                    }
                    4 -> {
                        ParkingManager.setReminder(activity, null)
                        Toast.makeText(activity, "התזכורת בוטלה", Toast.LENGTH_SHORT).show()
                    }
                }
                refresh(forceHistory = true)
            }.setNegativeButton("ביטול", null).show()
    }

    private fun parseTimeOnDate(text: String, baseMs: Long): Long? {
        val parts = text.trim().split(":")
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        if (h !in 0..23 || m !in 0..59) return null
        return Calendar.getInstance().apply {
            timeInMillis = baseMs
            set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, m)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun parseTodayTime(text: String): Long? {
        val parts = text.trim().split(":")
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        if (h !in 0..23 || m !in 0..59) return null
        return Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, m)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun trimNum(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else "%.2f".format(Locale.US, v)

    // ---------------- rendering ----------------
    fun refresh(forceHistory: Boolean = false) {
        if (!built || !::activeView.isInitialized) return
        try { refreshInner(forceHistory) } catch (e: Exception) {
            // Never crash the whole app from the parking tab; log the
            // cause with a stack head so the next report is diagnosable.
            AppLog.log("Parking refresh failed: ${e.javaClass.simpleName}: ${e.message} @ " +
                e.stackTrace.take(4).joinToString(" <- ") {
                    "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" })
            if (::distanceView.isInitialized)
                distanceView.text = "שגיאה במסך החניה — הפרטים בלוג האבחון"
        }
    }

    private fun refreshInner(forceHistory: Boolean = false) {
        val now = System.currentTimeMillis()
        val active = store.active()
        if (active == null) {
            // v1.6.5 (Roman): no "no active paid parking" label — just
            // show how long ago the last parking started. Refresh runs
            // every second while the tab is visible, so it stays current.
            val last = store.all().firstOrNull()
            activeView.text = when {
                ParkingManager.searching -> "מחפש מיקום חניה…"
                last == null -> "עוד לא נשמרה חניה"
                else -> {
                    val df = SimpleDateFormat("dd/MM HH:mm", Locale("he"))
                    val where = last.address
                        ?: if (last.lat != null) "מיקום שמור" else "בלי מיקום שמור"
                    "${ParkingLogic.formatSinceParked(now - last.startedAtMs)}\n" +
                        "$where · התחלה ${df.format(Date(last.startedAtMs))}"
                }
            }
            timerView.text = ""
        } else {
            val df = SimpleDateFormat("dd/MM HH:mm", Locale("he"))
            val where = active.address
                ?: if (active.lat != null) "מיקום שמור (כתובת לא זמינה)" else "בלי מיקום שמור"
            val type = when (active.paid) {
                PaidState.PAID -> "בתשלום"; PaidState.FREE -> "חופשית"; PaidState.UNKNOWN -> "לא צוין"
            }
            val cost = ParkingLogic.costEstimate(active.elapsedMs(now), active.hourlyRate)
            val reminder = active.reminderAtMs?.takeIf { it > now }
                ?.let { " · תזכורת ${SimpleDateFormat("HH:mm", Locale("he")).format(Date(it))}" } ?: ""
            activeView.text = "$where\nהתחלה ${df.format(Date(active.startedAtMs))} · $type" +
                (cost?.let { " · כ־${trimNum(it)} ₪" } ?: "") + reminder
            timerView.text = ParkingLogic.formatElapsed(active.elapsedMs(now))
        }
        val hasActive = active != null
        // Navigate to the selected/last parking even after the timer
        // ended; "חניתי פה" stays to fix a location-less active record.
        parkBtn.visibility = View.VISIBLE
        navBtn.visibility = if (selected()?.lat != null) View.VISIBLE else View.GONE
        endBtn.visibility = if (hasActive) View.VISIBLE else View.GONE
        editBtn.visibility = if (hasActive) View.VISIBLE else View.GONE
        reminderBtn.visibility = if (hasActive) View.VISIBLE else View.GONE
        renderMapAndArrow()
        val signature = store.all().joinToString("|") {
            "${it.id}:${it.endedAtMs}:${it.address}:${it.paid}"
        }
        if (forceHistory || signature != lastHistorySignature) {
            lastHistorySignature = signature
            renderHistory()
        }
    }

    private fun renderMapAndArrow() {
        val rec = selected()
        val cur = currentLoc
        applyHeading()
        if (rec?.lat != null && rec.lon != null && UiLogic.validLatLon(rec.lat!!, rec.lon!!)) {
            val parkPoint = GeoPoint(rec.lat!!, rec.lon!!)
            carMarker.position = parkPoint; setOverlay(carMarker, true)
            val acc = rec.accuracyM?.takeIf { it > 0 }
            if (acc != null && acc.isFinite()) {
                accuracyPoly.points = Polygon.pointsAsCircle(parkPoint, acc.toDouble())
                setOverlay(accuracyPoly, true)
            } else setOverlay(accuracyPoly, false)
            if (cur != null) {
                val curPoint = displayPoint() ?: GeoPoint(cur.latitude, cur.longitude)
                meMarker.position = curPoint; setOverlay(meMarker, true)
                linePoly.setPoints(listOf(curPoint, parkPoint)); setOverlay(linePoly, true)
                val dist = ParkingLogic.haversineM(cur.latitude, cur.longitude, rec.lat!!, rec.lon!!)
                if (navMode) {
                    // Navigation view: "אני" anchored bottom-center,
                    // zoom keeps the car on screen until the clamp;
                    // beyond it the edge arrow points to the car.
                    lastDistM = dist
                    lastBearingDeg = ParkingLogic.bearingDeg(
                        cur.latitude, cur.longitude, rec.lat!!, rec.lon!!)
                    centerNavMap()
                    updateEdgeArrow()
                }
                // Overview: auto-frame both markers; reframe only
                // when the distance bucket changes, so the map
                // doesn't jump on every GPS sample.
                val key = "${rec.id}:${UiLogic.zoomForDistanceM(dist)}"
                if (!navMode && autoFrame && key != lastFramedKey && map.width > 0 && map.height > 0) {
                    // Only frame once laid out: entering the tab, the
                    // map may still be 0x0 and zoomToBoundingBox with
                    // negative usable size is a crash candidate.
                    lastFramedKey = key
                    try {
                        val pad = UiLogic.boundsPaddingDeg(cur.latitude, cur.longitude, rec.lat!!, rec.lon!!)
                        val box = BoundingBox(
                            (maxOf(cur.latitude, rec.lat!!) + pad).coerceAtMost(85.0),
                            (maxOf(cur.longitude, rec.lon!!) + pad).coerceAtMost(180.0),
                            (minOf(cur.latitude, rec.lat!!) - pad).coerceAtLeast(-85.0),
                            (minOf(cur.longitude, rec.lon!!) - pad).coerceAtLeast(-180.0))
                        map.zoomToBoundingBox(box, true, dp(24))
                        if (map.zoomLevelDouble > 19.0) map.controller.setZoom(19.0)
                    } catch (e: Exception) {
                        AppLog.log("Parking frame failed: ${e.javaClass.simpleName}: ${e.message}")
                        try {
                            map.controller.setZoom(UiLogic.zoomForDistanceM(dist))
                            map.controller.setCenter(parkPoint)
                        } catch (_: Exception) {}
                    }
                }
            } else {
                setOverlay(meMarker, false); setOverlay(linePoly, false); setOverlay(conePoly, false)
                if (::edgeArrowView.isInitialized) edgeArrowView.visibility = View.GONE
                if (lastFramedKey != "park:${rec.id}") {
                    lastFramedKey = "park:${rec.id}"
                    map.controller.setZoom(17.0)
                    map.controller.setCenter(parkPoint)
                }
            }
            map.invalidate()
        } else {
            setOverlay(carMarker, false); setOverlay(accuracyPoly, false)
            setOverlay(linePoly, false)
            if (cur != null && UiLogic.validLatLon(cur.latitude, cur.longitude)) {
                meMarker.position = displayPoint() ?: GeoPoint(cur.latitude, cur.longitude)
                setOverlay(meMarker, true)
            } else { setOverlay(meMarker, false); setOverlay(conePoly, false) }
            map.invalidate()
        }
        if (rec?.lat == null || rec.lon == null || !UiLogic.validLatLon(rec.lat!!, rec.lon!!)) {
            lastBearingDeg = null; lastDistM = null
            arrowView.rotation = 0f
            distanceView.text = "אין מיקום שמור לחניה הנבחרת"
            return
        }
        if (cur == null) {
            lastBearingDeg = null; lastDistM = null
            distanceView.text = if (ParkingManager.hasLocationPermission(activity))
                "מחפש את המיקום הנוכחי…" else "אשר הרשאת מיקום כדי לראות כיוון ומרחק"
            return
        }
        val dist = ParkingLogic.haversineM(cur.latitude, cur.longitude, rec.lat!!, rec.lon!!)
        val bearing = ParkingLogic.bearingDeg(cur.latitude, cur.longitude, rec.lat!!, rec.lon!!)
        lastDistM = dist; lastBearingDeg = bearing
        if (dist < 20) {
            arrowView.text = "✓"; arrowView.rotation = 0f
            distanceView.text = "אתה קרוב לרכב · ${ParkingLogic.formatDistance(dist)}"
            return
        }
        arrowView.text = "⬆"
        arrowView.rotation = if (smoothedHeading != null)
            ParkingLogic.arrowRotationDeg(bearing, smoothedHeading!!) else 0f
        arrowView.contentDescription = "חץ לכיוון הרכב, ${ParkingLogic.compassText(bearing)}"
        distanceView.text = "${ParkingLogic.formatDistance(dist)} · ${ParkingLogic.compassText(bearing)}" +
            (rec.accuracyM?.let { " · מיקום משוער, דיוק כ־${it.toInt()} מ׳" } ?: "")
    }

    private fun renderHistory() {
        historyBox.removeAllViews()
        val all = store.all()
        if (all.isEmpty()) {
            historyBox.addView(tv("עדיין אין חניות. חניה תישמר בניתוק מהרכב או בלחיצה על ״חניתי פה״.",
                14f, textSub))
            return
        }
        val df = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("he"))
        for (rec in all) {
            val where = rec.address ?: if (rec.lat != null) "מיקום שמור" else "בלי מיקום"
            val type = when (rec.paid) {
                PaidState.PAID -> "בתשלום"; PaidState.FREE -> "חופשית"; PaidState.UNKNOWN -> ""
            }
            val cost = ParkingLogic.costEstimate(
                rec.elapsedMs(System.currentTimeMillis()), rec.hourlyRate)
            val line = tv(
                "${if (rec.active) "● " else ""}$where\n" +
                    "${df.format(Date(rec.startedAtMs))} · " +
                    ParkingLogic.formatElapsed(rec.elapsedMs(System.currentTimeMillis())) +
                    (if (type.isNotEmpty()) " · $type" else "") +
                    (cost?.let { " · כ־${trimNum(it)} ₪" } ?: ""),
                14.5f, textMain)
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                background = rounded(cardBg, 14)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
                addView(line.apply {
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                })
                addView(Button(activity).apply {
                    text = "מחק"; isAllCaps = false; textSize = 13f
                    background = rounded(cardBg, 10); setTextColor(accent)
                    setOnClickListener {
                        if (rec.active) ParkingManager.endActive(activity)
                        store.delete(rec.id)
                        if (selectedId == rec.id) selectedId = null
                        ParkingManager.updatePaidNotification(activity)
                        refresh(forceHistory = true)
                    }
                })
                setOnClickListener {
                    selectedId = rec.id
                    autoFrame = true; lastFramedKey = ""
                    refresh()
                }
            }
            historyBox.addView(row)
        }
    }
}

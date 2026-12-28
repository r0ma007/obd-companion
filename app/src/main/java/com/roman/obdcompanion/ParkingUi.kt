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
    // v1.8.0 single draw loop: sensors/location only set targets
    // (currentLoc = raw accepted fix, targetHeadingDeg); the ~10 Hz
    // draw loop alone advances the displayed point/heading/zoom
    // toward them in small steps and draws once per tick.
    // Distance/bearing always come from the raw fix.
    private var displayLat: Double? = null
    private var displayLon: Double? = null
    private var headingDeg: Double? = null
    private var targetHeadingDeg: Double? = null
    private var displayedZoom: Double? = null
    private var lastDrawAtMs = 0L
    // Car target cached by refresh, so the draw loop never re-reads
    // the store at 10 Hz.
    private var carPoint: GeoPoint? = null
    private var carId: Long? = null
    private var carAccuracyM: Float? = null
    private var accuracyKey = ""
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
    private lateinit var distancePillView: TextView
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
    private var useGpsHeading = false
    private var lastBearingDeg: Double? = null
    private var lastDistM: Double? = null
    private var built = false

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
        // v1.8.0: distance pill, shown whenever both locations are
        // known (car on or off the map, also under 20 m); positioned
        // by translation in the draw loop, no layout thrash.
        distancePillView = tv("⬆", 20f, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER
            background = rounded(teal, 14)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            visibility = View.GONE
            contentDescription = "מרחק לרכב"
        }
        root.addView(FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(-1, mapHeight).apply { topMargin = dp(12) }
            addView(map, FrameLayout.LayoutParams(-1, -1))
            addView(northBadge, FrameLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.TOP or Gravity.START
                marginStart = dp(8); topMargin = dp(8)
            })
            addView(distancePillView, FrameLayout.LayoutParams(-2, -2).apply {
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
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_center, 0, 0, 0)
            compoundDrawablePadding = dp(8)
            contentDescription = "תצוגת ניווט: אני בתחתית המפה, כיוון מבט למעלה"
        }
        mapRow.addView(navModeBtn)
        overviewBtn = button("סקירה") {
            navMode = false; autoFrame = true; lastFramedKey = ""
            updateModeButtons(); refresh()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6); topMargin = dp(8) }
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_compass, 0, 0, 0)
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
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_pin, 0, 0, 0)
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
        lastDrawAtMs = 0L
        handler.removeCallbacks(drawTick); handler.post(drawTick)
        refresh(forceHistory = true)
    }
    fun onHide() {
        if (!visible || !built) return
        visible = false
        currentLoc = null
        displayLat = null; displayLon = null
        pendingOutlier = null
        lastDrawAtMs = 0L
        handler.removeCallbacks(tick)
        handler.removeCallbacks(drawTick)
        if (::distancePillView.isInitialized) distancePillView.visibility = View.GONE
        stopSensors()
        try { map.onPause() } catch (_: Exception) {}
    }
    private val tick = object : Runnable {
        override fun run() { if (visible) { refresh(); handler.postDelayed(this, 1000) } }
    }

    /** The one draw loop (v1.8.0): ~10 Hz while the tab is visible,
     * stopped on hide. A failed frame is logged, never fatal, and
     * the loop still reschedules. */
    private val drawTick = object : Runnable {
        override fun run() {
            if (!visible || !built) return
            try { drawFrame() } catch (e: Exception) {
                AppLog.log("Parking draw failed: ${e.javaClass.simpleName}: ${e.message}")
            }
            if (visible) handler.postDelayed(this, 100)
        }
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
        val r = FloatArray(9); val o = FloatArray(3)
        SensorManager.getRotationMatrixFromVector(r, event.values)
        SensorManager.getOrientation(r, o)
        headingDeg = (Math.toDegrees(o[0].toDouble()) + 360.0) % 360.0
        updateHeadingTarget() // target only; the draw loop draws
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
                // Displayed point chases this raw fix in the draw
                // loop, interpolated between 1 Hz samples.
            }
            ParkingLogic.MeDecision.HOLD_OUTLIER -> { pendingOutlier = cand; return }
            ParkingLogic.MeDecision.REJECT -> return
        }
        if (visible && built) { updateHeadingTarget(); updateParkingTargets() }
    }

    /**
     * One clear heading source with hysteresis: GPS course only in a
     * steady walk (on above 1.5 m/s, off below 0.8 m/s), compass
     * otherwise. Sets the target only; the displayed heading chases
     * it in the draw loop (v1.8.0).
     */
    private fun updateHeadingTarget() {
        val cur = currentLoc
        val speed = cur?.speed ?: 0f
        if (cur != null && cur.hasBearing()) {
            if (speed > 1.5f) useGpsHeading = true
            else if (speed < 0.8f) useGpsHeading = false
        } else useGpsHeading = false
        val raw = if (useGpsHeading && cur != null) cur.bearing.toDouble()
            else headingDeg ?: return
        if (raw.isFinite()) targetHeadingDeg = raw
    }

    /** Smoothed displayed point, falling back to the raw fix. */
    private fun displayPoint(): GeoPoint? {
        val lat = displayLat; val lon = displayLon
        if (lat != null && lon != null && UiLogic.validLatLon(lat, lon))
            return GeoPoint(lat, lon)
        return currentLoc?.let { GeoPoint(it.latitude, it.longitude) }
    }

    /**
     * The single draw frame (v1.8.0, ~10 Hz while visible): advance
     * displayed heading + displayed point + displayed zoom together
     * in one small fixed step toward their targets, then set
     * orientation, center, cone, markers, line, arrow and distance
     * pill, and invalidate once. No dead zone and no separate
     * throttle: the loop rate and the fixed smoothing are the only
     * gates, so rotation and recentering can no longer fight.
     * Guarded like all map work (v1.6.2): laid-out map and valid
     * coordinates only; the caller logs and keeps the loop alive.
     */
    private fun drawFrame() {
        if (!::map.isInitialized) return
        val now = System.currentTimeMillis()
        val dt = if (lastDrawAtMs > 0) now - lastDrawAtMs else 100L
        lastDrawAtMs = now
        val cur = currentLoc
        // Advance displayed state toward targets, together.
        targetHeadingDeg?.let {
            smoothedHeading = UiLogic.smoothHeadingTimed(smoothedHeading, it, dt)
        }
        if (cur != null && UiLogic.validLatLon(cur.latitude, cur.longitude)) {
            val p = UiLogic.smoothDisplayPoint(
                displayLat, displayLon, cur.latitude, cur.longitude, dt)
            displayLat = p.first; displayLon = p.second
        }
        val heading = smoothedHeading
        val me = displayPoint()
        val car = carPoint
        // Orientation + north badge.
        map.mapOrientation = UiLogic.mapRotationDeg(
            heading, cur?.speed ?: 0f, navMode)
        if (::northBadge.isInitialized) northBadge.rotation = map.mapOrientation
        // Markers, accuracy circle, line, facing cone.
        if (car != null) {
            carMarker.position = car; setOverlay(carMarker, true)
            val acc = carAccuracyM?.takeIf { it > 0 && it.isFinite() }
            if (acc != null) {
                val key = "${car.latitude},${car.longitude},$acc"
                if (key != accuracyKey) {
                    accuracyKey = key
                    accuracyPoly.points = Polygon.pointsAsCircle(car, acc.toDouble())
                }
                setOverlay(accuracyPoly, true)
            } else { accuracyKey = ""; setOverlay(accuracyPoly, false) }
        } else { setOverlay(carMarker, false); setOverlay(accuracyPoly, false) }
        if (me != null && cur != null) {
            meMarker.position = me; setOverlay(meMarker, true)
            if (car != null) {
                linePoly.setPoints(listOf(me, car)); setOverlay(linePoly, true)
            } else setOverlay(linePoly, false)
            if (heading != null) {
                conePoly.points = conePoints(me, heading)
                setOverlay(conePoly, true)
            } else setOverlay(conePoly, false)
        } else {
            setOverlay(meMarker, false); setOverlay(linePoly, false)
            setOverlay(conePoly, false)
        }
        // Framing: navigation anchors "אני" bottom-center with a
        // continuously smoothed zoom (no 0.5 steps); overview is
        // north-up and reframes only on a distance-bucket change,
        // so manual pan/zoom there is left alone.
        if (map.width > 0 && map.height > 0) {
            if (navMode && me != null && cur != null) {
                val dist = lastDistM
                if (dist != null && dist.isFinite()) {
                    val targetZoom = UiLogic.navZoomContinuous(
                        dist, map.height, me.latitude)
                    displayedZoom = UiLogic.smoothZoom(displayedZoom, targetZoom, dt)
                }
                if (dist != null && dist.isFinite()) {
                    val zoom = displayedZoom ?: map.zoomLevelDouble
                    if (kotlin.math.abs(map.zoomLevelDouble - zoom) >= 0.01)
                        map.controller.setZoom(zoom)
                } else displayedZoom = map.zoomLevelDouble
                val offsetM = ParkingLogic.navCenterOffsetM(
                    map.height, me.latitude, map.zoomLevelDouble)
                val rad = Math.toRadians(heading ?: 0.0)
                val centerLat = me.latitude + offsetM * cos(rad) / 111_320.0
                val centerLon = me.longitude + offsetM * sin(rad) /
                    (111_320.0 * cos(Math.toRadians(me.latitude)))
                if (UiLogic.validLatLon(centerLat, centerLon))
                    map.controller.setCenter(GeoPoint(centerLat, centerLon))
            } else if (!navMode) {
                displayedZoom = map.zoomLevelDouble // track manual zoom
                frameOverviewIfNeeded(cur, car)
            } else if (car != null && cur == null &&
                lastFramedKey != "park:${carId}") {
                lastFramedKey = "park:${carId}"
                displayedZoom = 17.0
                map.controller.setZoom(17.0)
                map.controller.setCenter(car)
            }
        }
        // Direction arrow under the map: raw bearing, displayed heading.
        val bearing = lastBearingDeg; val dist = lastDistM
        if (::arrowView.isInitialized) {
            arrowView.rotation = if (bearing != null && dist != null &&
                dist >= 20 && heading != null)
                ParkingLogic.arrowRotationDeg(bearing, heading) else 0f
        }
        updateDistancePill(cur, car, bearing, dist, heading)
        map.invalidate()
    }

    /** Overview auto-frame (both markers, or the car alone), once
     * per distance bucket; errors logged, zoom fallback kept. */
    private fun frameOverviewIfNeeded(cur: Location?, car: GeoPoint?) {
        if (car == null) return
        if (cur == null) {
            if (lastFramedKey != "park:${carId}") {
                lastFramedKey = "park:${carId}"
                map.controller.setZoom(17.0)
                map.controller.setCenter(car)
            }
            return
        }
        val dist = lastDistM ?: return
        if (!autoFrame) return
        val key = "${carId}:${UiLogic.zoomForDistanceM(dist)}"
        if (key == lastFramedKey) return
        lastFramedKey = key
        try {
            val pad = UiLogic.boundsPaddingDeg(
                cur.latitude, cur.longitude, car.latitude, car.longitude)
            val box = BoundingBox(
                (maxOf(cur.latitude, car.latitude) + pad).coerceAtMost(85.0),
                (maxOf(cur.longitude, car.longitude) + pad).coerceAtMost(180.0),
                (minOf(cur.latitude, car.latitude) - pad).coerceAtLeast(-85.0),
                (minOf(cur.longitude, car.longitude) - pad).coerceAtLeast(-180.0))
            map.zoomToBoundingBox(box, true, dp(24))
            if (map.zoomLevelDouble > 19.0) map.controller.setZoom(19.0)
        } catch (e: Exception) {
            AppLog.log("Parking frame failed: ${e.javaClass.simpleName}: ${e.message}")
            try {
                map.controller.setZoom(UiLogic.zoomForDistanceM(dist))
                map.controller.setCenter(car)
            } catch (_: Exception) {}
        }
    }

    /**
     * Distance pill (v1.8.0): always shown when both locations are
     * known — car on the map or off it, any distance, also under
     * 20 m. In navigation view it sits at the car's projected spot
     * (clamped to the map edge when off screen); in overview at the
     * car's projected spot too. Glyph points relative to facing
     * (navigation) or north (overview); no extra wording.
     */
    private fun updateDistancePill(cur: Location?, car: GeoPoint?,
                                   bearing: Double?, dist: Double?,
                                   heading: Double?) {
        if (!::distancePillView.isInitialized) return
        if (cur == null || car == null || bearing == null || dist == null ||
            !dist.isFinite() || map.width <= 0 || map.height <= 0) {
            distancePillView.visibility = View.GONE
            return
        }
        val relDeg = if (navMode && heading != null) bearing - heading else bearing
        val glyph = if (dist < 20) "✓" else listOf(
            "⬆", "↗", "➡", "↘", "⬇", "↙", "⬅", "↖")[
            ((((relDeg + 22.5) % 360.0) + 360.0) % 360.0 / 45.0).toInt() % 8]
        val text = "$glyph ${ParkingLogic.formatDistance(dist)}"
        if (distancePillView.text.toString() != text) {
            distancePillView.text = text
            distancePillView.contentDescription =
                "מרחק לרכב ${ParkingLogic.formatDistance(dist)}"
        }
        // Projected car position, clamped inside the map.
        var xPx: Double; var yPx: Double
        if (navMode && heading != null) {
            val edge = ParkingLogic.edgeArrow(bearing - heading, dist,
                map.width, map.height, cur.latitude,
                map.zoomLevelDouble, dp(44).toDouble())
            xPx = edge.xPx; yPx = edge.yPx
            if (!edge.offScreen) yPx -= dp(52) // sit above the P marker
        } else {
            val pt = try {
                map.projection.toPixels(car, android.graphics.Point())
            } catch (_: Exception) { null }
            if (pt == null) { distancePillView.visibility = View.GONE; return }
            xPx = pt.x.toDouble(); yPx = pt.y.toDouble() - dp(52)
        }
        distancePillView.visibility = View.VISIBLE
        val w = distancePillView.width.takeIf { it > 0 } ?: dp(96)
        val h = distancePillView.height.takeIf { it > 0 } ?: dp(40)
        distancePillView.translationX = (xPx - w / 2).toFloat()
            .coerceIn(0f, (map.width - w).coerceAtLeast(0).toFloat())
        distancePillView.translationY = (yPx - h / 2).toFloat()
            .coerceIn(0f, (map.height - h).coerceAtLeast(0).toFloat())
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
        // One primary at a time: returning to the car, navigate wins;
        // "חניתי פה" is then only a location correction.
        parkBtn.background = rounded(if (hasActive) cardBg else teal, 14)
        parkBtn.setTextColor(if (hasActive) accent else Color.WHITE)
        parkBtn.compoundDrawablesRelative.filterNotNull()
            .forEach { it.setTint(if (hasActive) accent else Color.WHITE) }
        navBtn.visibility = if (selected()?.lat != null) View.VISIBLE else View.GONE
        endBtn.visibility = if (hasActive) View.VISIBLE else View.GONE
        editBtn.visibility = if (hasActive) View.VISIBLE else View.GONE
        reminderBtn.visibility = if (hasActive) View.VISIBLE else View.GONE
        updateParkingTargets()
        val signature = store.all().joinToString("|") {
            "${it.id}:${it.endedAtMs}:${it.address}:${it.paid}"
        }
        if (forceHistory || signature != lastHistorySignature) {
            lastHistorySignature = signature
            renderHistory()
        }
    }

    /**
     * Targets + texts only (v1.8.0): cache the car point and compute
     * raw distance/bearing for the draw loop and the labels under
     * the map. All map drawing happens in drawFrame, once per tick.
     * Distance is always in the label when both locations are known,
     * also under 20 m.
     */
    private fun updateParkingTargets() {
        val rec = selected()
        val cur = currentLoc
        if (rec?.lat == null || rec.lon == null ||
            !UiLogic.validLatLon(rec.lat!!, rec.lon!!)) {
            carPoint = null; carId = rec?.id; carAccuracyM = null
            lastBearingDeg = null; lastDistM = null
            arrowView.text = "⬆"
            distanceView.text = "אין מיקום שמור לחניה הנבחרת"
            return
        }
        carPoint = GeoPoint(rec.lat!!, rec.lon!!)
        carId = rec.id
        carAccuracyM = rec.accuracyM
        if (cur == null) {
            lastBearingDeg = null; lastDistM = null
            arrowView.text = "⬆"
            distanceView.text = if (ParkingManager.hasLocationPermission(activity))
                "מחפש את המיקום הנוכחי…" else "אשר הרשאת מיקום כדי לראות כיוון ומרחק"
            return
        }
        val dist = ParkingLogic.haversineM(cur.latitude, cur.longitude, rec.lat!!, rec.lon!!)
        val bearing = ParkingLogic.bearingDeg(cur.latitude, cur.longitude, rec.lat!!, rec.lon!!)
        lastDistM = dist; lastBearingDeg = bearing
        if (dist < 20) {
            arrowView.text = "✓"
            arrowView.contentDescription = "קרוב לרכב"
            distanceView.text = "אתה קרוב לרכב · ${ParkingLogic.formatDistance(dist)}"
            return
        }
        arrowView.text = "⬆"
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
                        AlertDialog.Builder(activity).setTitle("למחוק את החניה הזו?")
                            .setMessage(if (rec.active)
                                "זו החניה הפעילה — המחיקה גם תסיים אותה." else "המחיקה סופית.")
                            .setPositiveButton("מחק") { _, _ ->
                                if (rec.active) ParkingManager.endActive(activity)
                                store.delete(rec.id)
                                if (selectedId == rec.id) selectedId = null
                                ParkingManager.updatePaidNotification(activity)
                                refresh(forceHistory = true)
                            }.setNegativeButton("ביטול", null).show()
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

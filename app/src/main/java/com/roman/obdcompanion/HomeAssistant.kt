package com.roman.obdcompanion

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.KeyStore
import java.time.Instant
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.abs

/**
 * Home Assistant integration (v1.3): sends fuel level to a Home Assistant
 * webhook (Nabu Casa / Home Assistant Link), which updates an
 * input_number helper. See HOME-ASSISTANT-PLAN.md.
 *
 * The webhook URL is a secret: it is stored AES-GCM encrypted with a key
 * in the Android Keystore, never written to the diagnostics log, and
 * never shown back in the UI. Only HTTPS URLs are accepted.
 */

/** Pure logic, unit-tested in HomeAssistantTest. */
object HaLogic {
    /** Returns an error message in Hebrew, or null when the URL is usable. */
    fun validateUrl(raw: String): String? {
        val url = raw.trim()
        if (url.isEmpty()) return "הכתובת ריקה"
        if (url.any { it.isWhitespace() }) return "הכתובת מכילה רווחים"
        val uri = try { URI(url) } catch (_: Exception) { return "כתובת לא תקינה" }
        if (!uri.scheme.equals("https", ignoreCase = true))
            return "רק כתובת HTTPS מתקבלת (למשל כתובת ה־webhook של Nabu Casa)"
        if (uri.host.isNullOrEmpty()) return "בכתובת חסר שם שרת"
        if (!uri.userInfo.isNullOrEmpty()) return "כתובת עם שם משתמש/סיסמה אינה נתמכת"
        return null
    }

    fun isValidFuelLiters(v: Double?) = v != null && v.isFinite() && v in 0.0..200.0
    fun isValidFuelPct(v: Double?) = v != null && v.isFinite() && v in 0.0..100.0
    fun isValidOdometerKm(v: Double?) = v != null && v.isFinite() && v in 0.0..2_000_000.0

    /**
     * JSON payload with only the valid fields, or null when there is no
     * valid fuel value to send (the HA automation requires fuel_liters).
     */
    fun payload(fuelLiters: Double?, fuelPct: Double?, odometerKm: Double?, updatedAtMs: Long): String? {
        if (!isValidFuelLiters(fuelLiters)) return null
        val parts = mutableListOf<String>()
        parts += "\"fuel_liters\":${num(fuelLiters!!)}"
        if (isValidFuelPct(fuelPct)) parts += "\"fuel_pct\":${num(fuelPct!!)}"
        if (isValidOdometerKm(odometerKm)) parts += "\"odometer_km\":${num(odometerKm!!)}"
        parts += "\"updated_at\":\"${iso8601(updatedAtMs)}\""
        return parts.joinToString(",", "{", "}")
    }

    fun iso8601(epochMs: Long): String = Instant.ofEpochMilli(epochMs).toString()

    // ---- Send policy (v1.5.1, simplified at Roman's request) ----------
    // Simple and not excessive: first send on connect, then at most
    // every 5 minutes and only if fuel or odometer changed since the
    // last send, plus a guaranteed final send on disconnect/stop.
    // No stability sampling, no thresholds, no heartbeat: a long park
    // with no change sends nothing. Offline queue + backoff remain.
    enum class Reason { PERIODIC, FINAL, TEST }
    const val MIN_INTERVAL_MS = 5 * 60_000L

    fun decideSend(
        reason: Reason,
        lastSentLiters: Double?, lastSentOdoKm: Double?, lastSentAtMs: Long,
        newLiters: Double?, newOdoKm: Double?, nowMs: Long
    ): Boolean {
        if (!isValidFuelLiters(newLiters)) return false
        if (reason == Reason.TEST) return true
        if (!isValidFuelLiters(lastSentLiters)) return true // first send
        val changed = abs(newLiters!! - lastSentLiters!!) > 0.001 ||
            (isValidOdometerKm(newOdoKm) && isValidOdometerKm(lastSentOdoKm) &&
                abs(newOdoKm!! - lastSentOdoKm!!) > 0.001)
        if (!changed) return false
        if (reason == Reason.FINAL) return true
        return lastSentAtMs <= 0 || nowMs - lastSentAtMs >= MIN_INTERVAL_MS
    }

    /** Offline retry backoff by consecutive failures: 1m,2m,5m,10m,15m cap. */
    fun retryDelayMs(failedAttempts: Int): Long = when {
        failedAttempts <= 1 -> 60_000L
        failedAttempts == 2 -> 120_000L
        failedAttempts == 3 -> 300_000L
        failedAttempts == 4 -> 600_000L
        else -> 900_000L
    }

    /** True when a queued payload is due for another attempt. */
    fun retryDue(failedAttempts: Int, lastAttemptAtMs: Long, nowMs: Long): Boolean =
        lastAttemptAtMs <= 0 || nowMs - lastAttemptAtMs >= retryDelayMs(failedAttempts)

    /**
     * Permanent HTTP failure (v1.6.5): the webhook address itself is
     * rejected (wrong/revoked ID, bad request) and retrying the queue
     * forever cannot fix it. 408/429 and 5xx are transient and keep
     * the queue + backoff, as do network errors (no HTTP code).
     */
    fun isPermanentHttpFailure(code: Int): Boolean =
        code == 400 || code == 401 || code == 403 || code == 404 || code == 410

    /**
     * Exact Double storage in SharedPreferences (v1.6.5): an odometer
     * with tenths (generic PID A6) does not survive a 32-bit Float at
     * ~41,250 km (spacing ~0.004 km, above the 0.001 change threshold
     * and breaking pending equality). Store raw bits in a Long.
     */
    fun encodeDouble(v: Double): Long = java.lang.Double.doubleToRawLongBits(v)
    fun decodeDouble(bits: Long): Double = java.lang.Double.longBitsToDouble(bits)

    private fun num(v: Double): String {
        val rounded = Math.round(v * 10.0) / 10.0
        return if (rounded == Math.floor(rounded)) rounded.toLong().toString()
        else "%.1f".format(java.util.Locale.US, rounded)
    }
}

/** Persistent HA settings + send state. URL stored encrypted, never logged. */
class HaStore(ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("home_assistant", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = p.getBoolean("enabled", false)
        set(v) = p.edit().putBoolean("enabled", v).apply()

    val hasUrl: Boolean get() = !p.getString("urlEnc", null).isNullOrEmpty()

    /** Decrypted webhook URL, or null when unset / undecryptable. Never log this. */
    fun webhookUrl(): String? {
        val stored = p.getString("urlEnc", null) ?: return null
        val url = try {
            val raw = Base64.decode(stored, Base64.NO_WRAP)
            val iv = raw.copyOfRange(0, IV_BYTES)
            val ct = raw.copyOfRange(IV_BYTES, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Exception) { null }
        if (url == null) {
            // Key invalidated (lock-screen change etc.): the stored URL
            // can never be decrypted again. Clear it and say so, instead
            // of "URL saved" in the UI while every send silently queues.
            clearWebhookUrl()
            lastResult = "הכתובת השמורה לא ניתנת לפענוח (מפתח ההצפנה השתנה) — הזן את כתובת ה־webhook מחדש"
            LiveState.addLog("Home Assistant: stored webhook URL undecryptable — cleared, re-enter it")
        }
        return url
    }

    fun setWebhookUrl(url: String): Boolean = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val combined = cipher.iv + cipher.doFinal(url.trim().toByteArray(Charsets.UTF_8))
        // New destination: old send state/queue must not suppress or
        // leak into it.
        p.edit().putString("urlEnc", Base64.encodeToString(combined, Base64.NO_WRAP))
            .remove("pendingPayload").remove("pendingLiters").remove("pendingOdoKm")
            .remove("pendingOdoKmBits")
            .remove("pendingAttempts").remove("lastSentLiters")
            .remove("lastSentOdoKm").remove("lastSentOdoKmBits").remove("lastSentAt").commit()
        true
    } catch (_: Exception) { false }

    fun clearWebhookUrl() {
        p.edit().remove("urlEnc").remove("pendingPayload").remove("pendingLiters")
            .remove("pendingOdoKm").remove("pendingOdoKmBits").remove("pendingAttempts")
            .remove("lastSentLiters").remove("lastSentOdoKm").remove("lastSentOdoKmBits").remove("lastSentAt")
            .remove("lastAttemptAt").commit()
    }

    /**
     * Exact odometer storage (v1.6.5): Double raw bits in a Long key,
     * reading the legacy Float key when the bits key is absent
     * (migration from <=1.6.4; the Float value is approximate but it
     * is only a dedupe baseline). Writing removes the legacy key.
     */
    private fun getOdoKm(bitsKey: String, legacyKey: String): Double? {
        if (p.contains(bitsKey))
            return HaLogic.decodeDouble(p.getLong(bitsKey, 0L)).takeIf { it.isFinite() }
        return p.getFloat(legacyKey, Float.NaN).toDouble().takeIf { it.isFinite() }
    }
    private fun putOdoKm(bitsKey: String, legacyKey: String, v: Double?) {
        p.edit().apply {
            remove(legacyKey)
            if (v == null) remove(bitsKey) else putLong(bitsKey, HaLogic.encodeDouble(v))
        }.apply()
    }

    var lastSentLiters: Double?
        get() = p.getFloat("lastSentLiters", Float.NaN).toDouble().takeIf { it.isFinite() }
        set(v) = p.edit().apply {
            if (v == null) remove("lastSentLiters") else putFloat("lastSentLiters", v.toFloat())
        }.apply()

    var lastSentOdoKm: Double?
        get() = getOdoKm("lastSentOdoKmBits", "lastSentOdoKm")
        set(v) = putOdoKm("lastSentOdoKmBits", "lastSentOdoKm", v)
    var lastSentAtMs: Long
        get() = p.getLong("lastSentAt", 0L)
        set(v) = p.edit().putLong("lastSentAt", v).apply()
    /** Consecutive failed attempts for the queued payload (backoff). */
    var pendingAttempts: Int
        get() = p.getInt("pendingAttempts", 0)
        set(v) = p.edit().putInt("pendingAttempts", v).apply()

    var lastAttemptAtMs: Long
        get() = p.getLong("lastAttemptAt", 0L)
        set(v) = p.edit().putLong("lastAttemptAt", v).apply()

    /** Human-readable last result, e.g. "נשלח (HTTP 200)" — never contains the URL. */
    var lastResult: String
        get() = p.getString("lastResult", "")!!
        set(v) = p.edit().putString("lastResult", v).apply()

    /** One queued payload waiting for network, with its fuel value. */
    var pendingPayload: String?
        get() = p.getString("pendingPayload", null)
        set(v) { p.edit().apply {
            if (v == null) { remove("pendingPayload"); remove("pendingLiters"); remove("pendingOdoKm"); remove("pendingOdoKmBits") }
            else putString("pendingPayload", v)
        }.commit() }
    var pendingLiters: Double?
        get() = p.getFloat("pendingLiters", Float.NaN).toDouble().takeIf { it.isFinite() }
        set(v) = p.edit().apply {
            if (v == null) remove("pendingLiters") else putFloat("pendingLiters", v.toFloat())
        }.apply()
    /** Odometer of the queued payload, for final-send dedupe (v1.4). */
    var pendingOdoKm: Double?
        get() = getOdoKm("pendingOdoKmBits", "pendingOdoKm")
        set(v) = putOdoKm("pendingOdoKmBits", "pendingOdoKm", v)

    // Synchronized: two threads creating the key at once could each
    // generate one, the second overwriting the first and orphaning a
    // URL encrypted with it.
    private fun secretKey(): SecretKey = synchronized(KEY_LOCK) {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return@synchronized it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        gen.generateKey()
    }

    companion object {
        private val KEY_LOCK = Object()
        private const val KEY_ALIAS = "obd_ha_webhook"
        private const val IV_BYTES = 12
    }
}

/**
 * Sends payloads on a background thread. A network failure never touches
 * tracking: the latest payload is queued (one slot) and retried when the
 * network returns, on the next tracking start, and periodically while
 * tracking runs. No WorkManager dependency.
 */
object HaSender {
    /**
     * True only while actually connected to the car (v1.6.3). A queued
     * payload flushed merely because the app was opened at home made
     * HA look freshly updated with an old value. The queue now waits
     * for the next real car connection; its updated_at already holds
     * the original reading time and is never rebuilt.
     */
    @Volatile var carConnected = false
    @Volatile private var sending = false
    // In-flight snapshot recorded synchronously (review 1.5): dedupe
    // baseline must include it, else disconnect+shutdown double-send.
    @Volatile private var inFlightLiters: Double? = null
    @Volatile private var inFlightOdoKm: Double? = null
    @Volatile private var inFlightAtMs = 0L
    @Volatile private var pendingQueuedAtMs = 0L

    /**
     * Send current values if enabled, configured, and changed enough
     * (or forced). Returns true when a send was started.
     */
    fun maybeSend(ctx: Context, fuelLiters: Double?, fuelPct: Double?, odometerKm: Double?,
                  force: Boolean = false,
                  reason: HaLogic.Reason = HaLogic.Reason.PERIODIC,
                  readingAtMs: Long = System.currentTimeMillis()): Boolean {
        val store = HaStore(ctx.applicationContext)
        if (!store.enabled || !store.hasUrl) return false
        // Baseline includes a queued newer snapshot (liters AND
        // odometer), so disconnect+stop cannot double-send it, while
        // a final snapshot that differs at all still goes out (v1.4).
        val baseLiters = store.pendingLiters ?: inFlightLiters ?: store.lastSentLiters
        val baseOdo = store.pendingOdoKm ?: inFlightOdoKm ?: store.lastSentOdoKm
        // Newest wins over a queued older value: replace the one slot
        // and respect backoff (FINAL attempts immediately). Sending
        // directly over a pending queue lost the final value on failure.
        if (store.pendingPayload != null &&
            (store.pendingLiters != fuelLiters || store.pendingOdoKm != odometerKm)) {
            val payload = HaLogic.payload(fuelLiters, fuelPct, odometerKm,
                if (readingAtMs > 0) readingAtMs else System.currentTimeMillis())
                ?: return false
            store.pendingPayload = payload; store.pendingLiters = fuelLiters
            store.pendingOdoKm = odometerKm
            if (reason == HaLogic.Reason.FINAL ||
                HaLogic.retryDue(store.pendingAttempts, store.lastAttemptAtMs,
                    System.currentTimeMillis()))
                flushPending(ctx, force = reason == HaLogic.Reason.FINAL)
            return true
        }
        val decide = HaLogic.decideSend(
            if (force) HaLogic.Reason.TEST else reason,
            baseLiters, baseOdo, store.lastSentAtMs,
            fuelLiters, odometerKm, System.currentTimeMillis())
        if (!decide) return false
        // updated_at = when the value was READ, not when it is sent:
        // a final send after the car slept must not look brand new.
        val payload = HaLogic.payload(fuelLiters, fuelPct, odometerKm,
            if (readingAtMs > 0) readingAtMs else System.currentTimeMillis())
            ?: return false
        sendPayload(ctx.applicationContext, payload, fuelLiters!!, odometerKm)
        return true
    }

    /**
     * Retry the queued payload when due (backoff by consecutive
     * failures, see HaLogic.retryDelayMs). [force] is for the network-
     * returned callback, still floored at 30 s since the last attempt
     * so callback storms cannot flood the webhook.
     */
    fun flushPending(ctx: Context, force: Boolean = false) {
        // Guaranteed final update: a queued payload is sent as-is when
        // network/app allows, even disconnected — its updated_at holds
        // the ORIGINAL reading time and is never restamped, so HA
        // receipt time may renew but the value never claims to be new.
        val store = HaStore(ctx.applicationContext)
        if (!store.enabled || !store.hasUrl) return
        val payload = store.pendingPayload ?: return
        val liters = store.pendingLiters
        if (liters == null) { store.pendingPayload = null; return } // partial queue self-heal
        val now = System.currentTimeMillis()
        val due = if (force) now - store.lastAttemptAtMs >= 30_000L
                  else HaLogic.retryDue(store.pendingAttempts, store.lastAttemptAtMs, now)
        if (!due) return
        sendPayload(ctx.applicationContext, payload, liters, store.pendingOdoKm)
    }

    /** Explicit test send from the profile dialog; callback on a background thread. */
    fun sendTest(ctx: Context, fuelLiters: Double?, fuelPct: Double?, odometerKm: Double?,
                 onDone: (Boolean, String) -> Unit) {
        val appCtx = ctx.applicationContext
        val store = HaStore(appCtx)
        if (!store.hasUrl) { onDone(false, "לא נשמרה כתובת webhook"); return }
        val payload = HaLogic.payload(fuelLiters, fuelPct, odometerKm, System.currentTimeMillis())
        if (payload == null) {
            onDone(false, "אין ערך דלק ידוע עדיין — התחל מעקב או הדגמה קודם")
            return
        }
        sendPayload(appCtx, payload, fuelLiters!!, odometerKm, onDone, isTest = true)
    }

    private fun sendPayload(ctx: Context, payload: String, liters: Double,
                            odometerKm: Double? = null,
                            onDone: ((Boolean, String) -> Unit)? = null,
                            isTest: Boolean = false) {
        synchronized(this) {
            if (sending) {
                if (isTest) { // test never overwrites a real queued value
                    onDone?.invoke(false, "שליחה אחרת בתהליך — נסה שוב בעוד רגע")
                    return
                }
                val s = HaStore(ctx); s.pendingPayload = payload; s.pendingLiters = liters
                s.pendingOdoKm = odometerKm; pendingQueuedAtMs = System.currentTimeMillis()
                onDone?.invoke(false, "שליחה אחרת בתהליך — הערך נשמר לתור")
                return
            }
            sending = true
            inFlightLiters = liters; inFlightOdoKm = odometerKm
            inFlightAtMs = System.currentTimeMillis()
        }
        Thread {
            val store = HaStore(ctx)
            var ok = false
            var permanentFailure = false
            var result: String
            try {
                val url = store.webhookUrl() ?: throw IllegalStateException("no url")
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8000; readTimeout = 8000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                try { conn.inputStream?.close() } catch (_: Exception) {}
                conn.disconnect()
                ok = code in 200..299
                permanentFailure = !ok && HaLogic.isPermanentHttpFailure(code)
                result = when {
                    ok -> "נשלח בהצלחה (HTTP $code)"
                    permanentFailure ->
                        "הכתובת נדחתה על ידי Home Assistant (HTTP $code) — בדוק את כתובת ה־webhook"
                    else -> "השרת החזיר HTTP $code"
                }
            } catch (e: Exception) {
                // Exception messages can contain the URL — record only the type.
                result = "שגיאת רשת (${e.javaClass.simpleName}) — הערך נשמר ויישלח כשחוזרת רשת"
            }
            var flushNewer = false
            try {
                store.lastAttemptAtMs = System.currentTimeMillis()
                store.lastResult = result
                if (ok) {
                    if (!isTest) {
                        store.lastSentLiters = liters
                        store.lastSentAtMs = System.currentTimeMillis()
                        if (HaLogic.isValidOdometerKm(odometerKm)) store.lastSentOdoKm = odometerKm
                        store.pendingAttempts = 0
                    }
                    if (store.pendingPayload == payload) store.pendingPayload = null
                    else if (store.pendingPayload != null &&
                        pendingQueuedAtMs >= inFlightAtMs) flushNewer = true
                    else if (store.pendingPayload != null && !isTest) {
                        // Older queued value superseded by this newer send.
                        store.pendingPayload = null
                    }
                } else if (isTest) {
                    // Test failure queues nothing.
                } else if (permanentFailure) {
                    // v1.6.5: a rejected webhook address will never
                    // accept this payload — do not queue it, and drop
                    // the same payload if it was already queued. A
                    // newer queued value stays; it will fail the same
                    // way on its own attempt and clear itself then.
                    if (store.pendingPayload == payload) {
                        store.pendingPayload = null
                        store.pendingAttempts = 0
                    }
                } else {
                    store.pendingAttempts = store.pendingAttempts + 1
                    // Never overwrite a newer queued value with this older
                    // failed one; the newer payload stays and retries.
                    if (store.pendingPayload == null || store.pendingPayload == payload) {
                        store.pendingPayload = payload
                        store.pendingLiters = liters
                        store.pendingOdoKm = odometerKm
                    } else flushNewer = true
                }
            } catch (_: Exception) {
                // Store failure must not wedge `sending` forever.
            } finally {
                synchronized(this) { sending = false; inFlightLiters = null; inFlightOdoKm = null }
            }
            LiveState.addLog("Home Assistant: $result")
            onDone?.invoke(ok, result)
            if (flushNewer && ok) {
                // A newer value queued while this send was in flight:
                // send it now instead of waiting for the next flush event.
                val st = HaStore(ctx)
                val p2 = st.pendingPayload; val l2 = st.pendingLiters
                if (p2 != null && l2 != null) sendPayload(ctx, p2, l2, st.pendingOdoKm)
            }
        }.apply { isDaemon = true; start() }
    }
}

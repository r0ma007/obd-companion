package com.roman.obdcompanion

/** Synchronous ELM327 command channel over a Transport. Call from a worker thread only. */
class Elm(private val transport: Transport) : Transport.Listener {
    private val buf = StringBuilder()
    @Volatile var disconnectedReason: String? = null
    @Volatile var onDisconnect: ((String) -> Unit)? = null

    override fun onData(bytes: ByteArray) {
        synchronized(buf) {
            buf.append(String(bytes, Charsets.US_ASCII))
            // A faulty/rogue adapter flooding bytes without '>' must not
            // grow memory without bound; keep only the newest chunk.
            if (buf.length > 65_536) buf.delete(0, buf.length - 8192)
            (buf as Object).notifyAll()
        }
    }
    @Volatile private var lastTimedOut = false
    override fun onDisconnected(reason: String) {
        disconnectedReason = reason
        synchronized(buf) { (buf as Object).notifyAll() }
        onDisconnect?.invoke(reason)
    }

    /** Send a command, wait for '>' prompt or timeout. Returns raw text (may be empty). */
    @Synchronized
    fun cmd(command: String, timeoutMs: Long = 4000): String {
        // Never let a smuggled CR/LF turn one call into two ELM commands.
        val clean = command.replace("\r", "").replace("\n", "").trim()
        if (clean.isEmpty()) return ""
        if (lastTimedOut) {
            // Previous reply may still be in flight; drain to its '>' (or a
            // short grace period) so it is not read as this command's reply.
            val drainDeadline = System.currentTimeMillis() + 400
            synchronized(buf) {
                while (System.currentTimeMillis() < drainDeadline && !buf.contains('>') &&
                    disconnectedReason == null) {
                    try { (buf as Object).wait(50) } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt(); break
                    }
                }
            }
            lastTimedOut = false
        }
        synchronized(buf) { buf.setLength(0) }
        if (!transport.write((clean + "\r").toByteArray(Charsets.US_ASCII))) return ""
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(buf) {
            var interrupted = false
            while (System.currentTimeMillis() < deadline) {
                if (buf.contains('>')) break
                if (disconnectedReason != null) break
                val wait = deadline - System.currentTimeMillis()
                if (wait <= 0) break
                try { (buf as Object).wait(minOf(wait, 250)) } catch (e: InterruptedException) {
                    interrupted = true; break
                }
            }
            val out = buf.toString()
            lastTimedOut = !out.contains('>') && disconnectedReason == null
            if (interrupted) Thread.currentThread().interrupt()
            // Summary log (v1.6.4): raw TX/RX only for the first
            // sighting of each command after a connect, on a state
            // change (OK <-> NO DATA/error), or in verbose mode.
            // Logging every poll cycle flooded the log with
            // thousands of PID lines per drive.
            if (LogSummary.txRxGate.shouldLog(clean, out, AppLog.verbose)) {
                LiveState.addLog(">> $clean\n<< ${out.replace("\r", " ").replace("\n", " ").trim()}")
            }
            // Raw ring buffer for the share snapshot (v1.11.0):
            // every request/response, last ~5 minutes, VIN redacted.
            RawObdLog.add(clean, out, System.currentTimeMillis())
            return out
        }
    }

    fun init(): Boolean {
        cmd("ATZ", 6000)
        Thread.sleep(300)
        cmd("ATE0"); cmd("ATL0"); cmd("ATS0"); cmd("ATH0"); cmd("ATAT1")
        val proto = cmd("ATSP0", 6000)
        val probe = cmd("0100", 8000)
        return parsePidResponse(probe, 0x00) != null || proto.isNotEmpty() && parsePidResponse(cmd("0100", 8000), 0x00) != null
    }

    /**
     * Discover supported mode-01 PIDs via bitmaps.
     *
     * Several ECUs answer a functional request, each with its own
     * bitmap, and their order varies between sessions (car logs
     * 2026-12-19/20). Reading only the first reply truncated the
     * list at PID 0x41 when the sparse ECU answered first, so fuel
     * rate (5E) and coolant (67) were never polled. Union every
     * ECU bitmap in the reply instead.
     */
    fun discoverPids(): Set<Int> {
        val supported = mutableSetOf<Int>()
        var base = 0x00
        while (base <= 0xA0) {
            val found = bitmapPids(base, cmd("01%02X".format(base), 6000))
            if (found.isEmpty()) break
            supported += found
            if (!supported.contains(base + 0x20)) break
            base += 0x20
        }
        return supported
    }

    fun pid(pid: Int, timeoutMs: Long = 4000): List<Int>? =
        parsePidResponse(cmd("01%02X".format(pid), timeoutMs), pid)

    /** DTCs for mode 03/07/0A, or null when the car did not answer
     *  (NO DATA / timeout) — "not read" must not look like "no codes". */
    fun dtcs(mode: Int): List<String>? {
        val resp = cmd("%02X".format(mode), 8000)
        return parseDtcBytes(hexBytes(resp), mode)
    }

    companion object {
        /**
         * Parse DTC responses from several ECUs: [expect, count?, pairs...]
         * repeated. Pair alignment is respected, so a code byte equal to
         * the expect byte (e.g. C3xx = 0x83.. / ..0x43) does not split the
         * response. Returns null if no ECU answered at all.
         */
        fun parseDtcBytes(bytes: List<Int>, mode: Int): List<String>? {
            val expect = 0x40 + mode
            val out = mutableListOf<String>()
            var i = 0; var answered = false
            while (i < bytes.size) {
                if (bytes[i] != expect) { i++; continue }
                answered = true
                var j = i + 1
                // Optional count byte: trust it when it exactly fits the
                // remaining bytes up to the next ECU response / end.
                val count = bytes.getOrNull(j)
                if (count != null && count in 0..32) {
                    val end = j + 1 + count * 2
                    if (end <= bytes.size && (end == bytes.size || bytes[end] == expect)) {
                        out += Dtc.parse(bytes.subList(j, end)); i = end; continue
                    }
                }
                // No usable count: consume whole pairs until the next
                // expect byte at pair alignment or end of data.
                val payload = mutableListOf<Int>()
                while (j + 1 < bytes.size && bytes[j] != expect) {
                    payload += bytes[j]; payload += bytes[j + 1]; j += 2
                }
                if (j < bytes.size && bytes[j] != expect) { payload += bytes[j]; j++ }
                out += Dtc.parse(payload)
                i = j
            }
            return if (answered) out.distinct() else null
        }

        /**
         * Extract response bytes from raw ELM327 text.
         *
         * Handles plain responses ("410D00", multi-ECU "4100.. 4100..",
         * "4300 4300", "NO DATA", "7F..") and ISO-TP multi-frame
         * formatting, e.g. "00F 0:62B002E00000 1:003BB000A0A200
         * 2:0000AAAAAAAAAA": the declared length and the frame indices
         * are stripped, frames are reassembled in order and the result
         * is truncated to the declared length (dropping AA padding).
         * Without this, frame-index bytes shift every payload offset.
         */
        fun hexBytes(resp: String): List<Int> {
            // UDS responsePending (7F <service> 78, seen on smart-key
            // 7A5 22B007 2026-12-29) precedes the real ISO-TP reply;
            // leaving it in shifts every payload byte by 3.
            val clean = resp.uppercase().replace(Regex("7F[0-9A-F]{2}78"), " ")
                .replace("SEARCHING...", " ").replace("NO DATA", " ")
                .replace("CAN ERROR", " ").replace("UNABLE TO CONNECT", " ")
                .replace("STOPPED", " ").replace("ERROR", " ").replace("?", " ")
            val tokens = clean.split(Regex("\\s+")).filter { it.isNotEmpty() }
            val frameTok = Regex("^([0-9A-F]{1,2}):(.*)$")
            if (tokens.any { frameTok.matches(it) }) return reassembleIsoTp(tokens, frameTok)
            val out = mutableListOf<Int>()
            for (tok in clean.split(Regex("[^0-9A-F]+"))) {
                if (tok.length == 2) tok.toIntOrNull(16)?.let { out += it }
                else if (tok.length > 2 && tok.length % 2 == 0 && tok.all { it in "0123456789ABCDEF" }) {
                    // ATS0: bytes concatenated, e.g. 410C1AF8
                    var i = 0
                    while (i < tok.length) { tok.substring(i, i + 2).toIntOrNull(16)?.let { out += it }; i += 2 }
                }
            }
            return out
        }

        private fun reassembleIsoTp(tokens: List<String>, frameTok: Regex): List<Int> {
            val out = mutableListOf<Int>()
            var segment = mutableListOf<Int>()
            var declaredLen: Int? = null
            var inSegment = false
            fun flush() {
                if (!inSegment) return
                val len = declaredLen
                out += if (len != null && len in 1..segment.size) segment.subList(0, len) else segment
                segment = mutableListOf(); declaredLen = null; inSegment = false
            }
            fun addHex(hex: String) {
                val h = hex.filter { it in "0123456789ABCDEF" }
                var i = 0
                while (i + 2 <= h.length) { h.substring(i, i + 2).toIntOrNull(16)?.let { segment += it }; i += 2 }
            }
            for ((idx, tok) in tokens.withIndex()) {
                val m = frameTok.matchEntire(tok)
                if (m != null) {
                    val frameIdx = m.groupValues[1].toIntOrNull(16) ?: 0
                    if (frameIdx == 0 && inSegment) flush() // next ECU/message starts
                    inSegment = true
                    addHex(m.groupValues[2])
                } else if (!inSegment || (tok.matches(Regex("[0-9A-F]{1,3}")) &&
                        tokens.getOrNull(idx + 1)?.let { frameTok.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull(16) } == 0)) {
                    // Declared message length, e.g. "00F" before "0:...".
                    if (inSegment) flush()
                    declaredLen = tok.toIntOrNull(16)
                } else {
                    // Continuation bytes of the current frame (ATS1 spacing).
                    addHex(tok)
                }
            }
            flush()
            return out
        }
        /** Find 41 <pid> in possibly multi-ECU response; return data bytes after it (first ECU). */
        fun parsePidResponse(resp: String, pid: Int): List<Int>? =
            parsePidResponses(resp, pid).firstOrNull()

        /** Data bytes of every ECU's 41 <pid> reply in a multi-ECU response. */
        fun parsePidResponses(resp: String, pid: Int): List<List<Int>> {
            val bytes = hexBytes(resp)
            val out = mutableListOf<List<Int>>()
            var i = 0
            while (i < bytes.size - 1) {
                if (bytes[i] == 0x41 && bytes[i + 1] == pid) {
                    var end = bytes.size
                    for (j in i + 3 until bytes.size - 1) {
                        if (bytes[j] == 0x41 && bytes[j + 1] == pid) { end = j; break }
                    }
                    out += bytes.subList(i + 2, end)
                    i = end
                } else i++
            }
            return out
        }

        /**
         * Supported PIDs from a bitmap reply (0100/0120/0140/...),
         * unioned across every ECU that answered. Pure, unit-tested
         * against the real multi-ECU replies from the car logs in
         * both answer orders.
         */
        fun bitmapPids(base: Int, resp: String): Set<Int> {
            val supported = mutableSetOf<Int>()
            for (data in parsePidResponses(resp, base)) {
                if (data.size < 4) continue
                for (i in 0 until 32) {
                    if (data[i / 8] and (0x80 shr (i % 8)) != 0) supported += base + i + 1
                }
            }
            return supported
        }
        /** Parse UDS 62 B0 02 ... response for Hyundai/Kia cluster. */
        fun parseCluster(resp: String): List<Int>? {
            val bytes = hexBytes(resp)
            for (i in 0 until bytes.size - 2) {
                if (bytes[i] == 0x62 && bytes[i + 1] == 0xB0 && bytes[i + 2] == 0x02) {
                    return bytes.subList(i + 3, bytes.size)
                }
            }
            return null
        }

        data class ClusterValues(val fuelLiters: Double?, val odometerKm: Double?)

        /**
         * Community formula (Torque CSV): Fuel_Volume = E*0.5 L,
         * Odometer = INT24(G:H:I) km, where A is the first payload byte
         * after 62B002. Out-of-range values are dropped individually:
         * the fuel byte reads 0xFF in some cluster states while the
         * odometer stays valid (seen in the 2026-12-19 car log).
         */
        fun clusterValues(data: List<Int>, tankLiters: Double): ClusterValues {
            if (data.size < 9) return ClusterValues(null, null)
            val fuelL = data[4] * 0.5
            val odo = ((data[6] shl 16) or (data[7] shl 8) or data[8]).toDouble()
            return ClusterValues(
                fuelLiters = fuelL.takeIf { it in 0.0..(tankLiters * 1.3) },
                odometerKm = odo.takeIf { it in 1.0..2_000_000.0 }
            )
        }

        data class ClusterFuelUpdate(val pct: Double, val runRefuelCheck: Boolean)

        /**
         * How a cluster fuel reading is applied (v1.2.1 fix): the
         * displayed percent always follows the liters on every read.
         * Only the first fuel reading of a session also runs the
         * existing refuel check / baseline update; later reads must
         * not touch the baseline, because cluster fuel noise is
         * ~±2 L while driving and smart refuel detection is planned
         * separately (REFUEL-PLAN.md). Before this fix the percent
         * was set only when it was still null, so it froze at the
         * first cluster read while the liters kept moving.
         */
        fun clusterFuelUpdate(
            fuelLiters: Double,
            sensorFullLiters: Double,
            firstFuelThisSession: Boolean
        ): ClusterFuelUpdate = ClusterFuelUpdate(
            // Percent of sender-full (v1.8.2): the sender saturates
            // below tank volume, so full reading = 100%.
            pct = (fuelLiters / sensorFullLiters * 100.0).coerceIn(0.0, 100.0),
            runRefuelCheck = firstFuelThisSession
        )

        /**
         * PID 0x67 engine coolant temperature (SAE J1979), used when
         * PID 0x05 is unsupported: A = supported-sensor bits
         * (bit 0 = sensor 1, bit 1 = sensor 2), B = sensor 1 temp - 40,
         * C = sensor 2 temp - 40. Falls back to sensor 1 when the
         * bitmap is unclear. Not yet verified on Roman's car.
         */
        fun parseCoolant67(data: List<Int>): Double? {
            if (data.size < 2) return null
            val supported = data[0]
            return when {
                supported and 0x01 != 0 -> data[1] - 40.0
                supported and 0x02 != 0 && data.size >= 3 -> data[2] - 40.0
                else -> data[1] - 40.0
            }
        }
    }
}

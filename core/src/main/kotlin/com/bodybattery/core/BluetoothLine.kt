package com.bodybattery.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import org.json.JSONObject

/**
 * Raised when a line exceeds [BluetoothLine.MAX_BYTES].
 *
 * The stream is then left mid-line, so the caller must close the session: there
 * is no way to resynchronise on a line that was not terminated.
 */
class LineTooLongException(val limit: Int) : Exception("line longer than $limit bytes")

/**
 * Framing and validation for the Bluetooth line protocol.
 *
 * This lives in `core`, with no Android dependency, so the socket edge can be
 * tested on a plain JVM: an oversized line, a deeply nested payload, an
 * oversized RR array, out-of-range values and a full batch of 200 readings.
 *
 * The exchange itself does not change: one [Reading] as JSON on one line, one
 * state line back.
 */
object BluetoothLine {

    /** One decoded line: a reading, or a night report sent at waking. */
    sealed class WireMessage {
        data class Measurement(val reading: Reading) : WireMessage()
        data class Night(val report: SleepReport) : WireMessage()
    }

    /**
     * Longest accepted line, in bytes.
     *
     * Measured on the real serializer: one reading carrying a 30-value RR array
     * is 258 bytes, so a batch of 200 readings is 51 800 bytes including the
     * newlines. The cap is twice that — enough for such a batch, while still
     * bounding the memory a peer can make the phone allocate.
     */
    const val MAX_BYTES: Int = 104_000

    /** Upper bound of a plausible heart rate, in bpm. */
    const val MAX_HEART_RATE: Double = 250.0

    /** Upper bound of a plausible acceleration standard deviation, in m/s2. */
    const val MAX_ACTIVITY: Double = 50.0

    /** Longest RR series kept; longer ones are truncated. */
    const val MAX_RR_VALUES: Int = 100

    /** Plausible RR interval, in milliseconds: outside, the value is dropped. */
    const val MIN_RR_MS: Double = 250.0
    const val MAX_RR_MS: Double = 2_000.0

    /** Plausible reading window, in seconds; outside, the default is used. */
    const val MAX_DURATION_S: Double = 3_600.0
    const val DEFAULT_DURATION_S: Double = 10.0

    /** Plausible step count for one reading. */
    const val MAX_STEPS: Int = 100_000

    /** Largest clock skew tolerated between watch and phone, in milliseconds. */
    const val MAX_CLOCK_SKEW_MS: Long = 10 * 60_000L

    /** Oldest watch timestamp still accepted; older readings are re-stamped. */
    const val MAX_READING_AGE_MS: Long = 14L * 24 * 60 * 60_000L

    /**
     * Reads one line, bounded to [limit] bytes.
     *
     * The terminator is consumed but not returned. A trailing carriage return
     * is stripped so CRLF peers work too.
     *
     * @return the line, or null at end of stream.
     * @throws LineTooLongException when the line exceeds [limit]; the caller
     *         must close the session.
     */
    fun readBoundedLine(input: InputStream, limit: Int = MAX_BYTES): String? {
        val out = ByteArrayOutputStream(256)
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else decode(out)
            if (b == '\n'.code) return decode(out)
            out.write(b)
            if (out.size() > limit) throw LineTooLongException(limit)
        }
    }

    private fun decode(out: ByteArrayOutputStream): String =
        String(out.toByteArray(), Charsets.UTF_8).removeSuffix("\r")

    /**
     * Decodes one line, reading or night report.
     *
     * The `type` field is the only discriminator; a line without it is a
     * reading, so the reading format did not change. The two `Error`s a hostile
     * payload can raise are caught here as well.
     */
    fun parseMessage(line: String, nowMs: Long = System.currentTimeMillis()): WireMessage? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("{")) return null
        val type = try {
            JSONObject(trimmed).optString(Protocol.KEY_TYPE)
        } catch (_: StackOverflowError) {
            null
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
        if (type == Protocol.TYPE_SLEEP) {
            val report = try {
                sleepReportFromJson(trimmed)
            } catch (_: StackOverflowError) {
                null
            } catch (_: OutOfMemoryError) {
                null
            } ?: return null
            return WireMessage.Night(report)
        }
        val reading = parseReadingLine(trimmed, nowMs) ?: return null
        return WireMessage.Measurement(reading)
    }

    /**
     * Parses one line defensively.
     *
     * A line that does not start with `{` is rejected without parsing. The two
     * `Error`s a hostile payload can raise in the JSON reader — deep nesting
     * and memory exhaustion — are caught **around the parse only**, so they
     * reject the line instead of killing the bridge thread. Out-of-range values
     * are clamped rather than rejected, so a slightly odd sensor value still
     * counts.
     */
    fun parseReadingLine(line: String, nowMs: Long = System.currentTimeMillis()): Reading? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("{")) return null
        val parsed = try {
            readingFromJson(trimmed)
        } catch (_: StackOverflowError) {
            null
        } catch (_: OutOfMemoryError) {
            null
        } ?: return null
        return sanitize(parsed, nowMs)
    }

    /**
     * Brings a parsed reading into the ranges the model and the protocol accept.
     *
     * Out-of-range numbers are clamped or replaced rather than rejected: a
     * sensor that briefly reports nonsense must not cost the whole reading.
     * A watch clock that is implausible is replaced by the phone clock, which is
     * the engine's time base anyway; batches replayed after a disconnection stay
     * valid as long as they are less than [MAX_READING_AGE_MS] old.
     */
    fun sanitize(reading: Reading, nowMs: Long = System.currentTimeMillis()): Reading {
        val rr = reading.rr
            .filter { it.isFinite() && it >= MIN_RR_MS && it <= MAX_RR_MS }
            .take(MAX_RR_VALUES)
        val duration = if (reading.durationS.isFinite() &&
            reading.durationS >= 0.0 && reading.durationS <= MAX_DURATION_S
        ) {
            reading.durationS
        } else {
            DEFAULT_DURATION_S
        }
        val watchTime = if (reading.watchTimeMs >= nowMs - MAX_READING_AGE_MS &&
            reading.watchTimeMs <= nowMs + MAX_CLOCK_SKEW_MS
        ) {
            reading.watchTimeMs
        } else {
            nowMs
        }
        return reading.copy(
            watchTimeMs = watchTime,
            heartRate = clampFinite(reading.heartRate, MAX_HEART_RATE),
            activity = clampFinite(reading.activity, MAX_ACTIVITY),
            rr = rr,
            steps = reading.steps.coerceIn(0, MAX_STEPS),
            durationS = duration,
        )
    }

    /** A non-finite value is not usable and falls back to zero. */
    private fun clampFinite(value: Double, max: Double): Double =
        if (value.isFinite()) value.coerceIn(0.0, max) else 0.0
}
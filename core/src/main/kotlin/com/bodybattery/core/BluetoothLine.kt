package com.bodybattery.core

import java.io.ByteArrayOutputStream
import java.io.InputStream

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
     * Parses one line defensively.
     *
     * A line that does not start with `{` is rejected without parsing. The two
     * `Error`s a hostile payload can raise in the JSON reader — deep nesting
     * and memory exhaustion — are caught **around the parse only**, so they
     * reject the line instead of killing the bridge thread. Out-of-range values
     * are clamped rather than rejected, so a slightly odd sensor value still
     * counts.
     */
    fun parseReadingLine(line: String): Reading? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("{")) return null
        val parsed = try {
            readingFromJson(trimmed)
        } catch (_: StackOverflowError) {
            null
        } catch (_: OutOfMemoryError) {
            null
        } ?: return null
        return sanitize(parsed)
    }

    /** Clamps a parsed reading to the ranges the model accepts. */
    fun sanitize(reading: Reading): Reading = reading.copy(
        heartRate = clampFinite(reading.heartRate, MAX_HEART_RATE),
        activity = clampFinite(reading.activity, MAX_ACTIVITY),
        rr = if (reading.rr.size > MAX_RR_VALUES) {
            reading.rr.take(MAX_RR_VALUES)
        } else {
            reading.rr
        },
    )

    /** A non-finite value is not usable and falls back to zero. */
    private fun clampFinite(value: Double, max: Double): Double =
        if (value.isFinite()) value.coerceIn(0.0, max) else 0.0
}
package com.bodybattery.core

import java.io.ByteArrayInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The phone reads the watch's lines off a socket. These tests cover the edge
 * that used to be unbounded: an oversized line, a hostile JSON payload, a
 * nonsensical RR array, out-of-range values and a full batch.
 */
class BluetoothLineTest {

    private fun stream(vararg lines: String): ByteArrayInputStream =
        ByteArrayInputStream(lines.joinToString("").toByteArray(Charsets.UTF_8))

    /** A fixed phone clock, so the timestamp tests are deterministic. */
    private val now = 1_700_000_000_000L

    private fun readingLine(
        heartRate: Double = 62.0,
        activity: Double = 0.03,
        rr: String = "[]",
        duration: Double = 30.0,
        steps: Int = 0,
        watchTimeMs: Long = 1L,
    ): String = """{"v":1,"t":$watchTimeMs,"heartRate":$heartRate,"act":$activity,""" +
        """"steps":$steps,"duration":$duration,"worn":true,"rr":$rr,"seq":1}"""

    @Test
    fun `a normal line is read, then end of stream`() {
        val input = stream("{\"v\":1}\n")
        assertEquals("{\"v\":1}", BluetoothLine.readBoundedLine(input))
        assertNull(BluetoothLine.readBoundedLine(input))
    }

    @Test
    fun `a CRLF terminator is accepted`() {
        val input = stream("{\"v\":1}\r\n")
        assertEquals("{\"v\":1}", BluetoothLine.readBoundedLine(input))
    }

    @Test
    fun `a line one byte over the limit is rejected`() {
        val payload = "{" + "a".repeat(BluetoothLine.MAX_BYTES)
        val input = ByteArrayInputStream(payload.toByteArray(Charsets.UTF_8))
        assertFailsWith<LineTooLongException> {
            BluetoothLine.readBoundedLine(input)
        }
    }

    @Test
    fun `a line exactly at the limit is accepted`() {
        val payload = "{" + "a".repeat(BluetoothLine.MAX_BYTES - 1)
        val input = ByteArrayInputStream((payload + "\n").toByteArray(Charsets.UTF_8))
        assertEquals(BluetoothLine.MAX_BYTES, BluetoothLine.readBoundedLine(input)?.length)
    }

    @Test
    fun `a line that does not start with a brace is rejected`() {
        assertNull(BluetoothLine.parseReadingLine("[]"))
        assertNull(BluetoothLine.parseReadingLine("not json at all"))
        assertNull(BluetoothLine.parseReadingLine(""))
    }

    @Test
    fun `a deeply nested payload is rejected without crashing`() {
        val depth = 20_000
        val payload = buildString {
            repeat(depth) { append("{\"a\":") }
            append("1")
            repeat(depth) { append("}") }
        }
        assertNull(
            BluetoothLine.parseReadingLine(payload),
            "deep nesting must reject the line, not kill the reader",
        )
    }

    @Test
    fun `an oversized rr array is clamped to one hundred values`() {
        val values = (1..500).joinToString(",") { "1000" }
        val reading = assertNotNull(
            BluetoothLine.parseReadingLine(readingLine(rr = "[$values]")),
        )
        assertEquals(BluetoothLine.MAX_RR_VALUES, reading.rr.size)
    }

    @Test
    fun `out of range values are clamped, not rejected`() {
        val high = assertNotNull(
            BluetoothLine.parseReadingLine(readingLine(heartRate = 999.0, activity = 999.0)),
        )
        assertEquals(BluetoothLine.MAX_HEART_RATE, high.heartRate)
        assertEquals(BluetoothLine.MAX_ACTIVITY, high.activity)

        val low = assertNotNull(
            BluetoothLine.parseReadingLine(readingLine(heartRate = -10.0, activity = -1.0)),
        )
        assertEquals(0.0, low.heartRate)
        assertEquals(0.0, low.activity)
    }

    @Test
    fun `rr values outside 250-2000 ms are dropped`() {
        val values = listOf(0, 100, 249, 250, 800, 1999, 2000, 2001, 5000)
            .joinToString(",")
        val reading = assertNotNull(
            BluetoothLine.parseReadingLine(readingLine(rr = "[$values]"), now),
        )
        assertEquals(listOf(250.0, 800.0, 1999.0, 2000.0), reading.rr)
    }

    @Test
    fun `duration outside 0-3600 seconds falls back to ten`() {
        assertEquals(
            10.0,
            assertNotNull(
                BluetoothLine.parseReadingLine(readingLine(duration = 9_999.0), now),
            ).durationS,
        )
        assertEquals(
            10.0,
            assertNotNull(
                BluetoothLine.parseReadingLine(readingLine(duration = -5.0), now),
            ).durationS,
        )
        assertEquals(
            120.0,
            assertNotNull(
                BluetoothLine.parseReadingLine(readingLine(duration = 120.0), now),
            ).durationS,
        )
    }

    @Test
    fun `steps are clamped to the plausible range`() {
        assertEquals(
            0,
            assertNotNull(BluetoothLine.parseReadingLine(readingLine(steps = -10), now)).steps,
        )
        assertEquals(
            BluetoothLine.MAX_STEPS,
            assertNotNull(
                BluetoothLine.parseReadingLine(readingLine(steps = 999_999), now),
            ).steps,
        )
    }

    @Test
    fun `an implausible watch clock is replaced by the phone clock`() {
        val yesterday = now - 24 * 3_600_000L
        assertEquals(
            yesterday,
            assertNotNull(
                BluetoothLine.parseReadingLine(readingLine(watchTimeMs = yesterday), now),
            ).watchTimeMs,
        )
        assertEquals(
            now,
            assertNotNull(
                BluetoothLine.parseReadingLine(
                    readingLine(watchTimeMs = now - 15L * 24 * 3_600_000L),
                    now,
                ),
            ).watchTimeMs,
        )
        assertEquals(
            now,
            assertNotNull(
                BluetoothLine.parseReadingLine(
                    readingLine(watchTimeMs = now + 11 * 60_000L),
                    now,
                ),
            ).watchTimeMs,
        )
    }

    @Test
    fun `a night report is decoded as a night, not a reading`() {
        val report = SleepReport(1_000_000L, 1_600_000L, 420.0, 0.9)
        val message = BluetoothLine.parseMessage(report.toJson(), now)
        assertTrue(
            message is BluetoothLine.WireMessage.Night,
            "a sleep message must not be parsed as a reading",
        )
        assertEquals(
            420.0,
            (message as BluetoothLine.WireMessage.Night).report.durationMin,
        )
    }

    @Test
    fun `a reading is still decoded as a reading`() {
        val message = BluetoothLine.parseMessage(readingLine(heartRate = 61.0), now)
        assertTrue(message is BluetoothLine.WireMessage.Measurement)
        assertEquals(
            61.0,
            (message as BluetoothLine.WireMessage.Measurement).reading.heartRate,
        )
    }

    @Test
    fun `an implausible night report is rejected`() {
        assertNull(BluetoothLine.parseMessage("""{"type":"sleep","durationMin":0}""", now))
        assertNull(BluetoothLine.parseMessage("""{"type":"sleep","durationMin":99999}""", now))
    }

    @Test
    fun `a full batch of two hundred readings is accepted`() {
        val readings = List(200) { index ->
            Reading(
                watchTimeMs = 1_000_000 + index * 30_000L,
                heartRate = 58.0 + index % 10,
                rr = List(30) { 1000.0 + it },
                activity = 0.03,
                steps = index,
                durationS = 30.0,
                watchWorn = true,
            )
        }
        val payload = readings.mapIndexed { index, reading ->
            reading.toJson(index.toLong()) + "\n"
        }.joinToString("")

        val input = ByteArrayInputStream(payload.toByteArray(Charsets.UTF_8))
        val phoneClock = readings.last().watchTimeMs + 60_000L
        val parsed = ArrayList<Reading>(200)
        repeat(200) {
            val line = assertNotNull(BluetoothLine.readBoundedLine(input))
            parsed.add(assertNotNull(BluetoothLine.parseReadingLine(line, phoneClock)))
        }
        assertNull(BluetoothLine.readBoundedLine(input), "the batch must end after 200 lines")

        assertEquals(200, parsed.size)
        assertEquals(readings.first().heartRate, parsed.first().heartRate)
        assertEquals(readings.last().watchTimeMs, parsed.last().watchTimeMs)
        assertEquals(30, parsed.first().rr.size)
    }
}
package com.bodybattery.core

import java.io.ByteArrayInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The phone reads the watch's lines off a socket. These tests cover the edge
 * that used to be unbounded: an oversized line, a hostile JSON payload, a
 * nonsensical RR array, out-of-range values and a full batch.
 */
class BluetoothLineTest {

    private fun stream(vararg lines: String): ByteArrayInputStream =
        ByteArrayInputStream(lines.joinToString("").toByteArray(Charsets.UTF_8))

    private fun readingLine(
        heartRate: Double = 62.0,
        activity: Double = 0.03,
        rr: String = "[]",
    ): String = """{"v":1,"t":1,"heartRate":$heartRate,"act":$activity,""" +
        """"steps":0,"duration":30.0,"worn":true,"rr":$rr,"seq":1}"""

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
        val parsed = ArrayList<Reading>(200)
        repeat(200) {
            val line = assertNotNull(BluetoothLine.readBoundedLine(input))
            parsed.add(assertNotNull(BluetoothLine.parseReadingLine(line)))
        }
        assertNull(BluetoothLine.readBoundedLine(input), "the batch must end after 200 lines")

        assertEquals(200, parsed.size)
        assertEquals(readings.first().heartRate, parsed.first().heartRate)
        assertEquals(readings.last().watchTimeMs, parsed.last().watchTimeMs)
        assertEquals(30, parsed.first().rr.size)
    }
}
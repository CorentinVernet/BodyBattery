package com.bodybattery.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Exchange contract between the watch and the phone.
 *
 * The watch sends [Reading]s on [MEASUREMENT_PATH]; the phone returns its state
 * on [STATE_PATH] so that the watch can also display the gauge.
 */
object Protocol {
    const val MEASUREMENT_PATH = "/bodybattery/reading"
    const val STATE_PATH = "/bodybattery/state"
    const val VERSION = 1

    /**
     * Network service type advertised by the phone.
     *
     * The watch discovers the phone through this type (DNS-SD), which avoids
     * any hard-coded IP address: anyone can install both apps, on any network,
     * without configuring anything.
     */
    const val TYPE_SERVICE_NSD = "_bodybattery._tcp"

    /** Human-readable name of the advertised service. */
    const val NOM_SERVICE_NSD = "BodyBattery"

    /**
     * Bluetooth RFCOMM service.
     *
     * The watch and the phone are paired at the system level, so a plain
     * Bluetooth socket between them works without Play Services. That matters:
     * it is the only channel that keeps working when the phone is on mobile data
     * and the watch is not on Wi-Fi, and the Data Layer does not deliver on every
     * device pair.
     *
     * Both sides must use the same UUID.
     */
    const val BLUETOOTH_UUID = "5b0d3c8e-2f4a-4c1b-9a77-8e6f0d2b4c11"
    const val BLUETOOTH_SERVICE_NAME = "BodyBattery"

    /** Ends a request/response exchange on the Bluetooth channel. */
    const val END_OF_BATCH = "END"

    /**
     * Prefix of the measurement items.
     *
     * Each reading goes out on a **unique** path rather than always
     * overwriting the same item. Two reasons:
     *  - the Data Layer keeps only the last item of a path, so rewriting the
     *    same path can prevent the intermediate ones from being synchronised
     *    with the phone;
     *  - delivery becomes verifiable: an item that disappears after being read
     *    is proof that the phone really did receive everything.
     */
    const val MEASUREMENT_PREFIX = "/bodybattery/reading/"

    /** Path of a reading from its sequence number. */
    fun measurementPath(sequence: Long): String = "$MEASUREMENT_PREFIX$sequence"

    /** True if the path matches a reading (fixed or numbered path). */
    fun isMeasurementPath(path: String?): Boolean =
        path != null && (path == MEASUREMENT_PATH || path.startsWith(MEASUREMENT_PREFIX))

    /** Key of the sequence counter included in each reading. */
    const val SEQUENCE_KEY = "seq"

    /**
     * Item published by the phone with the address of its local server.
     *
     * This is the fallback channel: when the Data Layer does not deliver the
     * readings, the watch posts its data over HTTP to this address. The phone
     * publishes its IP and the watch reads it — that direction is reliable.
     */
    const val ADDRESS_PATH = "/bodybattery/address"

    /**
     * Message sent by the watch to request the server address.
     *
     * Without this explicit request, the watch would have to wait for the
     * phone's next publication (up to 30 s) before being able to send anything.
     * The phone replies by republishing its address.
     */
    const val ADDRESS_REQUEST_PATH = "/bodybattery/address-request"
}

/** Address of the phone's server, published in the Data Layer. */
data class PhoneAddress(val ip: String, val port: Int)

fun addressToJson(a: PhoneAddress): String =
    """{"ip":"${a.ip}","port":${a.port}}"""

fun addressFromJson(text: String): PhoneAddress? = try {
    val o = JSONObject(text)
    val ip = o.optString("ip", "")
    val port = o.optInt("port", 0)
    if (ip.isBlank() || port <= 0 || port > 65535) null else PhoneAddress(ip, port)
} catch (e: Exception) {
    null
}

fun Reading.toJson(sequence: Long): String {
    val o = JSONObject(toJson())
    o.put(Protocol.SEQUENCE_KEY, sequence)
    return o.toString()
}

/** Sequence number of a message, 0 if absent. */
fun sequenceFromJson(text: String): Long = try {
    JSONObject(text).optLong(Protocol.SEQUENCE_KEY, 0L)
} catch (e: Exception) {
    0L
}

fun Reading.toJson(): String {
    val o = JSONObject()
    o.put("v", Protocol.VERSION)
    o.put("t", watchTimeMs)
    o.put("heartRate", heartRate)
    o.put("act", activity)
    o.put("steps", steps)
    o.put("duration", durationS)
    o.put("worn", watchWorn)
    if (rr.isNotEmpty()) {
        val a = JSONArray()
        rr.forEach { a.put(it) }
        o.put("rr", a)
    }
    return o.toString()
}

fun readingFromJson(text: String): Reading? = try {
    val o = JSONObject(text)
    val rrJson = o.optJSONArray("rr")
    val rr = if (rrJson == null) emptyList() else
        (0 until rrJson.length()).map { rrJson.optDouble(it, 0.0) }.filter { it > 0.0 }
    Reading(
        watchTimeMs = o.optLong("t", 0L),
        heartRate = o.optDouble("heartRate", 0.0),
        rr = rr,
        activity = o.optDouble("act", 0.0),
        steps = o.optInt("steps", 0),
        durationS = o.optDouble("duration", 10.0),
        watchWorn = o.optBoolean("worn", true),
    )
} catch (e: Exception) {
    null
}

/** Compact state returned to the watch: level, trend, phase. */
fun etatVersJson(e: BatteryState): String {
    val o = JSONObject()
    o.put("v", Protocol.VERSION)
    o.put("level", e.level)
    o.put("percentage", e.percentage)
    o.put("strain", e.strain)
    o.put("phase", e.phase.name)
    o.put("heartRate", e.heartRate)
    o.put("tendance", e.trendPerMin)
    o.put("t", e.updatedAtMs)
    return o.toString()
}

data class ReceivedState(
    val level: Double,
    val percentage: Int,
    val strain: Double,
    val phase: Phase,
    val heartRate: Double,
    val trendPerMin: Double,
    val tMs: Long,
)

fun stateFromJson(text: String): ReceivedState? = try {
    val o = JSONObject(text)
    ReceivedState(
        level = o.optDouble("level", 0.0),
        percentage = o.optInt("percentage", 0),
        strain = o.optDouble("strain", 0.0),
        phase = if (o.optString("phase") == "ASLEEP") Phase.ASLEEP else Phase.AWAKE,
        heartRate = o.optDouble("heartRate", 0.0),
        trendPerMin = o.optDouble("tendance", 0.0),
        tMs = o.optLong("t", 0L),
    )
} catch (e: Exception) {
    null
}

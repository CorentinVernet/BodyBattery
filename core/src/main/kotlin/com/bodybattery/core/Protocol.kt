package com.bodybattery.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Exchange contract between the watch and the phone.
 *
 * The watch sends one [Reading] per line over the RFCOMM socket; the phone
 * answers with its state on one line, so the watch can also display the gauge.
 */
object Protocol {
    const val VERSION = 1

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

    /**
     * Second RFCOMM service, hosted by the **watch**.
     *
     * The main channel is opened by the watch, which is what lets it send a
     * reading whenever it wants. A phone-triggered sync goes the other way, so
     * the watch also listens here: the phone connects, asks for a sync, and
     * goes away. Listening costs nothing while it is idle, and it is the only
     * way to get fresh data on demand without the watch polling the phone.
     */
    const val SYNC_UUID = "c41f0a7d-6b22-4f8e-9c3a-1d5b7e904a22"
    const val SYNC_SERVICE_NAME = "BodyBatterySync"

    /** Type marker of a sync request, sent by the phone on [SYNC_UUID]. */
    const val TYPE_SYNC = "sync"

    /** Ends a request/response exchange on the Bluetooth channel. */
    const val END_OF_BATCH = "END"

    /** Key of the sequence counter included in each reading. */
    const val SEQUENCE_KEY = "seq"

    /**
     * Type marker of a night report.
     *
     * Readings carry no `type` field, so the format of a reading is unchanged;
     * the watch sends one night report, once, when it detects the waking.
     */
    const val TYPE_SLEEP = "sleep"
    const val KEY_TYPE = "type"
}

fun Reading.toJson(sequence: Long): String {
    val o = JSONObject(toJson())
    o.put(Protocol.SEQUENCE_KEY, sequence)
    return o.toString()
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
    if (watchBattery in 0..100) o.put("wb", watchBattery)
    if (syncIntervalMin > 0L) o.put("si", syncIntervalMin)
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
        watchBattery = o.optInt("wb", -1),
        syncIntervalMin = o.optLong("si", 0L),
    )
} catch (e: Exception) {
    null
}

/** The phone's answer on the sync channel: what the watch did with the request. */
data class SyncAck(
    val accepted: Boolean,
    /** Readings the watch had waiting when it answered. */
    val queued: Int = 0,
    /** Interval the watch is using between two automatic syncs, in minutes. */
    val intervalMin: Long = 0L,
    /** Charge of the watch's battery, -1 when unknown. */
    val watchBattery: Int = -1,
    val reason: String? = null,
)

fun syncRequestToJson(): String = JSONObject()
    .put(Protocol.KEY_TYPE, Protocol.TYPE_SYNC)
    .put("v", Protocol.VERSION)
    .toString()

fun syncAckToJson(ack: SyncAck): String {
    val o = JSONObject()
    o.put("type", "syncAck")
    o.put("v", Protocol.VERSION)
    o.put("accepted", ack.accepted)
    o.put("queued", ack.queued)
    o.put("interval", ack.intervalMin)
    if (ack.watchBattery in 0..100) o.put("wb", ack.watchBattery)
    if (!ack.reason.isNullOrBlank()) o.put("reason", ack.reason)
    return o.toString()
}

/** Parses the watch's answer; null when the line is not one. */
fun syncAckFromJson(text: String): SyncAck? = try {
    val o = JSONObject(text)
    if (o.optString(Protocol.KEY_TYPE) != "syncAck") {
        null
    } else {
        SyncAck(
            accepted = o.optBoolean("accepted", false),
            queued = o.optInt("queued", 0),
            intervalMin = o.optLong("interval", 0L),
            watchBattery = o.optInt("wb", -1),
            reason = o.optString("reason").ifBlank { null },
        )
    }
} catch (_: Exception) {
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

/**
 * One night report, sent by the watch at waking.
 *
 * This is a separate message on the same line protocol: `type` tells it apart
 * from a reading without touching the reading format.
 */
fun SleepReport.toJson(): String {
    val o = JSONObject()
    o.put(Protocol.KEY_TYPE, Protocol.TYPE_SLEEP)
    o.put("v", Protocol.VERSION)
    o.put("start", startMs)
    o.put("end", endMs)
    o.put("durationMin", durationMin)
    o.put("quality", quality)
    return o.toString()
}

/** Parses a night report; null when the text is not one, or is implausible. */
fun sleepReportFromJson(text: String): SleepReport? = try {
    val o = JSONObject(text)
    if (o.optString(Protocol.KEY_TYPE) != Protocol.TYPE_SLEEP) {
        null
    } else {
        val duration = o.optDouble("durationMin", 0.0)
        if (!duration.isFinite() || duration < 1.0 || duration > 16.0 * 60.0) {
            null
        } else {
            SleepReport(
                startMs = o.optLong("start", 0L),
                endMs = o.optLong("end", 0L),
                durationMin = duration,
                quality = o.optDouble("quality", 0.8).coerceIn(0.0, 1.0),
            )
        }
    }
} catch (_: Exception) {
    null
}

package com.bodybattery.wear

import com.bodybattery.core.ReceivedState

/**
 * Last state received from the phone. The service writes it, the screen reads
 * it: this is the return path through the Data Layer, which keeps the watch
 * from showing a frozen value.
 */
object WatchState {
    @Volatile
    var dernierEtat: ReceivedState? = null
        private set

    @Volatile
    var nbPaquetsEnvoyes: Long = 0L
        private set

    @Volatile
    var tDernierEnvoiMs: Long = 0L
        private set

    /** Number of items the phone has read and deleted: a real acknowledgement. */
    @Volatile
    var accusesRecus: Long = 0L
        private set

    @Volatile
    var lastMessage: String = ""

    /**
     * True while the collection service is alive.
     *
     * Written by `CollectionService.onCreate`/`onDestroy`: the activity can thus
     * show the correct button state even after being recreated, without going
     * through `ActivityManager.getRunningServices`, which only sees its own
     * process.
     */
    @Volatile
    var collecteEnCours: Boolean = false

    /** Readings sent over the Data Layer (Bluetooth) when Wi-Fi is unavailable. */
    @Volatile
    var nbHorsLigne: Long = 0L
        private set

    /** Last send channel used: "Wi-Fi", "Bluetooth" or empty. */
    @Volatile
    var dernierCanal: String = ""

    /**
     * True when Health Services reports that the watch is not worn.
     *
     * This is not a failure: with no skin contact there is no heart rate, and
     * the gauge runs on movement alone. The screen says so explicitly rather
     * than showing "HR --" with no explanation.
     */
    @Volatile
    var montreNonPortee: Boolean = false

    fun majEtat(e: ReceivedState) {
        dernierEtat = e
    }

    fun majEnvoi(nb: Long) {
        nbPaquetsEnvoyes = nb
        tDernierEnvoiMs = System.currentTimeMillis()
    }

    fun updateAcknowledged(nb: Long) {
        accusesRecus = nb
    }

    fun majHorsLigne(nb: Long) {
        nbHorsLigne = nb
    }
}

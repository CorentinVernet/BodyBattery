package com.bodybattery.core

/**
 * A real night recorded by the phone's journal, used by the sleep tests.
 *
 * Each token is `minutesSinceFirstReading;heartRate;activity;worn`. Only
 * relative offsets are kept: no date, no clock hour, no device identifier.
 *
 * The sequence is the one the app got wrong in the field: a sleeping heart rate
 * of 58-72 bpm, a turn-over every twenty to thirty minutes, one off-wrist
 * reading in the middle of the night, and the strong movements of the morning.
 */
internal object RecordedNight {

    val DATA = """
        0.0;83.9;0.610;1 11.2;88.0;0.610;1 11.3;88.0;0.050;1 31.1;88.0;0.050;1
        31.1;75.3;0.877;1 54.9;73.5;0.039;1 77.8;74.0;0.548;1 100.1;69.6;0.432;1
        130.5;71.8;0.037;1 159.7;70.3;0.581;1 161.7;72.0;0.576;1 176.7;63.8;0.052;1
        197.4;63.9;0.200;1 197.6;58.0;0.200;1 226.2;67.2;0.312;1 262.2;61.5;0.033;1
        293.4;62.1;0.039;0 293.5;0.0;0.039;0 313.1;66.1;0.335;1 349.8;62.1;0.245;1
        362.2;57.0;0.118;1 363.8;57.0;0.281;1 380.3;57.0;0.192;1 406.5;64.9;0.067;1
        420.6;66.8;0.064;1 420.8;60.0;0.064;1 421.3;60.0;0.064;1 421.8;60.0;0.064;1
        422.3;60.0;0.064;1 422.8;60.0;0.060;1 423.3;60.0;0.060;1 424.1;60.0;0.064;1
        424.2;60.0;0.038;1 424.7;60.0;0.038;1 449.5;61.9;0.045;1 449.6;66.0;0.045;1
        450.3;66.0;0.045;1 451.5;66.0;0.060;1 452.2;66.0;0.060;1 454.7;66.0;0.045;1
        454.8;109.3;1.456;1 455.4;98.0;1.456;1 459.2;98.0;1.456;1 459.9;98.0;1.701;1
        465.0;98.0;1.701;1 470.0;98.0;1.688;1 475.0;99.8;2.941;1 480.0;108.0;2.941;1
        485.0;64.0;1.550;1
    """.trimIndent()
}
package com.absreader.data.prefs

import kotlinx.serialization.Serializable

/** How the audiobook player behaves. Saved as one JSON value; missing fields take their defaults. */
@Serializable
data class ListeningSettings(
    /** Go back a little when playback resumes after a pause, more after a longer one. */
    val autoRewind: Boolean = true,
    /** The back button, the notification's and the headset's previous button, in seconds. */
    val jumpBackSeconds: Int = 10,
    /** The forward button, the notification's and the headset's next button, in seconds. */
    val jumpForwardSeconds: Int = 30,
    /** Shaking the phone while the sleep timer runs (or just after it paused) starts it again. */
    val shakeToResetSleep: Boolean = true,
    /** The sound fades out in the last seconds before the sleep timer pauses. */
    val sleepFadeOut: Boolean = true,
    /** A sleep timer starts by itself when playback starts at night. */
    val autoSleep: Boolean = false,
    /** When the automatic sleep timer window starts and ends, in minutes after midnight. */
    val autoSleepStartMinute: Int = 22 * 60,
    val autoSleepEndMinute: Int = 6 * 60,
    /** How long the automatic sleep timer runs, in minutes. */
    val autoSleepMinutes: Int = 30,
)

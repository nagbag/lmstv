package lmstv.app

/** Live sync numbers from the player, shown in Settings > Sync. Same process, so a plain object. */
object SyncStats {
    /** Measured audio clock vs system clock, parts per million; + = audio runs fast. null = not measured yet. */
    @Volatile var driftPpm: Double? = null
    /** Rate error against the sync group, from LMS's nudges over the last 30 s of play. */
    @Volatile var groupErrorPpm: Double? = null
    /** Rate correction currently applied, ppm (+ = playing faster). */
    @Volatile var correctionPpm: Double = 0.0
    @Volatile var lmsCorrections: Int = 0
    @Volatile var lastCorrection: String? = null
    @Volatile var lastCorrectionAt: Long = 0
}

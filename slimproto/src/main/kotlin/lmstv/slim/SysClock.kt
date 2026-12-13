package lmstv.slim

/**
 * The system clock the player runs on (System.nanoTime: monotonic, doesn't count deep sleep).
 *
 * Only there so tests and the desktop player can pretend to be a device whose clock runs fast
 * or slow ([skewPpm]); on a real device it's always System.nanoTime.
 */
object SysClock {
    /** Tests/desktop only: this "device's" clock runs this many ppm fast. */
    @Volatile var skewPpm = 0.0
    private val base = System.nanoTime()

    fun nanoTime(): Long {
        val s = skewPpm
        val n = System.nanoTime()
        return if (s == 0.0) n else base + ((n - base) * (1 + s * 1e-6)).toLong()
    }

    /** A [nanoTime] value as real System.nanoTime (to compare with other processes). */
    fun toReal(n: Long): Long {
        val s = skewPpm
        return if (s == 0.0) n else base + ((n - base) / (1 + s * 1e-6)).toLong()
    }
}

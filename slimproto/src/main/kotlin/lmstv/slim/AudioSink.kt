package lmstv.slim

/**
 * Where decoded audio goes: AudioTrack on Android, a simulated DAC in tests.
 * Always stereo, 32-bit float, interleaved L/R.
 *
 * The sink plays continuously once opened (the engine writes silence when there's nothing to
 * play), so its clock never stops and [timestamp] stays valid. Frames are counted from [open]
 * and from 0 again after [flush]. Everything in sync depends on [timestamp] being honest.
 */
interface AudioSink {
    /** Open for [rate] Hz and start playing. Frame counting starts at 0. */
    fun open(rate: Int)
    /** Queue [frames] frames. May block while the device buffer is full. */
    fun write(buf: FloatArray, frames: Int)
    /** Which frame (counted from open/flush) is at the DAC at [SinkTimestamp.nanoTime]; null until known. */
    fun timestamp(): SinkTimestamp?
    /**
     * Frames (since open/flush) the device has taken from our buffer so far: Android's play
     * head. Ahead of [timestamp]'s frame by the latency after it (mixer, HAL, HDMI, TV), which
     * can be 100 ms or more. Pacing must use this, not [timestamp], or the device's own buffer
     * runs dry. null = not available.
     */
    fun headPosition(): Long? = null
    /** Device buffering in frames: a fallback until [timestamp] gives real numbers. */
    val latencyFrames: Int
    /** Times the device ran dry. The clock-drift measurement restarts when this changes. */
    val underruns: Int get() = 0
    /**
     * Times the output moved to another device (e.g. phone speaker to Bluetooth). Latency and
     * timestamps change with it, so timing is measured again from scratch.
     */
    val routeChanges: Int get() = 0
    /** The device won't start playing until this many frames are queued (Android's start threshold). */
    val startThresholdFrames: Int get() = 0
    /** Drop everything not yet played and keep playing. Frame counting restarts at 0. */
    fun flush()
    fun close()
}

/**
 * [frame] was at the DAC at [nanoTime] (System.nanoTime clock). [exact] = false for a rough
 * fallback (e.g. before Android has a real timestamp): fine for pacing, not for measuring drift.
 */
class SinkTimestamp(val frame: Long, val nanoTime: Long, val exact: Boolean = true)

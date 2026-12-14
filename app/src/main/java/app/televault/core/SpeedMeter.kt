package app.televault.core

/** Rolling transfer-speed estimate from (time, bytesDone) samples. Pure logic, unit-tested. */
class SpeedMeter(private val windowMs: Long = 5_000) {
    private val samples = ArrayDeque<Pair<Long, Long>>()

    @Synchronized
    fun add(nowMs: Long, bytesDone: Long): Long {
        // Reset on restart/resume jumps so the estimate stays honest.
        val last = samples.lastOrNull()
        if (last != null && bytesDone < last.second) samples.clear()
        samples.addLast(nowMs to bytesDone)
        while (samples.size > 2 && nowMs - samples.first().first > windowMs) {
            samples.removeFirst()
        }
        val first = samples.first()
        val dt = nowMs - first.first
        if (dt <= 0) return 0
        val db = bytesDone - first.second
        if (db <= 0) return 0
        return db * 1000 / dt
    }

    @Synchronized
    fun reset() = samples.clear()
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = -1
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return String.format("%.1f %s", value, units[unit])
}

fun formatSpeed(bytesPerSecond: Long): String =
    if (bytesPerSecond <= 0) "—" else formatBytes(bytesPerSecond) + "/s"

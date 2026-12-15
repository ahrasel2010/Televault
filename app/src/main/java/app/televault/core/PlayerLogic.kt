package app.televault.core

/**
 * Pure helpers for the streaming player, kept Android-free so the
 * black-screen detection and diagnostics wording are unit-testable.
 */
object PlayerLogic {

    /** Aspect ratio (w/h) for the player box; 16:9 until known. */
    fun aspectRatio(width: Int, height: Int, rotationDegrees: Int): Float {
        if (width <= 0 || height <= 0) return 16f / 9f
        val rotated = rotationDegrees == 90 || rotationDegrees == 270
        val w = if (rotated) height else width
        val h = if (rotated) width else height
        // Clamp so an extreme panorama/portrait clip cannot push the
        // dialog buttons off screen.
        return (w.toFloat() / h.toFloat()).coerceIn(0.5f, 2.4f)
    }

    /**
     * True when audio is playing but no video frame has rendered for
     * a while — the "black screen, sound only" failure. The UI then
     * tells the user instead of leaving a silent black box.
     */
    fun isBlackScreen(
        isPlaying: Boolean,
        firstFrameRendered: Boolean,
        playingForMs: Long,
    ): Boolean = isPlaying && !firstFrameRendered && playingForMs > BLACK_SCREEN_AFTER_MS

    const val BLACK_SCREEN_AFTER_MS = 8_000L

    /** One-line codec summary shown under the player for support. */
    fun codecSummary(
        mimeType: String?,
        width: Int,
        height: Int,
        frameRate: Float,
        bitrate: Int,
    ): String {
        val codec = when {
            mimeType == null -> "unknown codec"
            mimeType.contains("hevc", ignoreCase = true) -> "HEVC"
            mimeType.contains("avc", ignoreCase = true) -> "H.264"
            mimeType.contains("vp9", ignoreCase = true) -> "VP9"
            mimeType.contains("av01", ignoreCase = true) -> "AV1"
            else -> mimeType.substringAfterLast('/')
        }
        val parts = mutableListOf(codec)
        if (width > 0 && height > 0) parts += "${width}×$height"
        if (frameRate > 0f) parts += "${frameRate.toInt()} fps"
        if (bitrate > 0) parts += "${bitrate / 1_000_000} Mbps"
        return parts.joinToString(" • ")
    }
}

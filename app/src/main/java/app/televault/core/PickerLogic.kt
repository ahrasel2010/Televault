package app.televault.core

/**
 * Mime types for ActivityResultContracts.OpenMultipleDocuments when
 * any file may be chosen: an EMPTY array.
 *
 * Passing arrayOf("star/star") puts "star/star" inside EXTRA_MIME_TYPES,
 * which HyperOS's DocumentsUI rejects with
 * IllegalArgumentException — the picker never opens (seen on the
 * user's Xiaomi 13, TeleVault 0.4.2 Vault "Add documents"). The
 * OpenAnyDocuments contract strips EXTRA_MIME_TYPES entirely and
 * leaves the plain any-file type "star/star".
 */
fun documentPickerMimeTypes(): Array<String> = emptyArray()

/** Short grace kept after an external launch fails (see below). */
const val EXTERNAL_FLOW_FAILURE_GRACE_MS = 20_000L

/**
 * Grace expiry after a picker/permission launch throws.
 *
 * Clearing the grace at once (the old behaviour) let the
 * backgrounding that follows a failed launch reach
 * lockOnBackground with no grace left, so the Vault locked and
 * threw the user onto the PIN screen next to the error notice.
 * Keeping a short grace covers that stray onStop; the next
 * ON_RESUME (onForeground) ends it. If the user really left,
 * checkAutoLock locks once the grace expires while backgrounded,
 * whatever the idle auto-lock setting is.
 */
fun externalGraceAfterFailure(nowMs: Long): Long =
    nowMs + EXTERNAL_FLOW_FAILURE_GRACE_MS

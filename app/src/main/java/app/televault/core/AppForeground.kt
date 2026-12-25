package app.televault.core

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Whether the UI is in the foreground. A background Auto Backup for
 * a different account must never switch the Telegram client under
 * the user while they are looking at the app; when the app is
 * closed it may start that account's session itself and close it
 * again afterwards.
 */
object AppForeground {
    private val foreground = AtomicBoolean(false)
    val isForeground: Boolean get() = foreground.get()
    fun set(value: Boolean) = foreground.set(value)
}

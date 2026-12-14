package app.televault.td

import android.content.Context
import app.televault.data.IndexDb
import app.televault.data.SecretStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The one TelegramRepository for the whole process. The UI and the Auto
 * Backup worker must share it: two TDLib clients on the same database
 * directory would corrupt each other's session.
 */
object RepositoryProvider {
    @Volatile
    private var instance: TelegramRepository? = null

    fun get(context: Context): TelegramRepository =
        instance ?: synchronized(this) {
            instance ?: TelegramRepository(
                context = context.applicationContext,
                secretStore = SecretStore(context.applicationContext),
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                db = IndexDb.get(context.applicationContext),
            ).also { instance = it }
        }
}

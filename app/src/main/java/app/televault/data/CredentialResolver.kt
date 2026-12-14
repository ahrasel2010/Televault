package app.televault.data

import app.televault.BuildConfig

/** Where the active Telegram API credentials came from. */
enum class ApiSource { Embedded, Own, None }

/**
 * Single place that decides which api_id/api_hash the app runs with, shared
 * by the UI and the Auto Backup worker (they must never disagree, and must
 * never run two TDLib clients on the same database).
 *
 * Public builds embed NO credentials: [embedded] is null and every user
 * enters their own in the setup wizard. The embedded path exists only for
 * an optional private friends-only build.
 */
object CredentialResolver {
    val embedded: ApiCredentials? =
        if (BuildConfig.EMBEDDED_API_ID > 0 &&
            ApiCredentials.validate(
                BuildConfig.EMBEDDED_API_ID.toString(), BuildConfig.EMBEDDED_API_HASH,
            ) == null
        ) {
            ApiCredentials(BuildConfig.EMBEDDED_API_ID, BuildConfig.EMBEDDED_API_HASH.lowercase())
        } else {
            null
        }

    fun resolve(secretStore: SecretStore): Pair<ApiCredentials?, ApiSource> {
        val own = secretStore.loadCredentials()
        return when {
            secretStore.useOwnApi && own != null -> own to ApiSource.Own
            embedded != null -> embedded to ApiSource.Embedded
            own != null -> own to ApiSource.Own
            else -> null to ApiSource.None
        }
    }
}

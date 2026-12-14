package app.televault.td

import app.televault.core.Diagnostics
import app.televault.core.TransferLogic
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class TdException(val code: Int, message: String) : Exception("[$code] $message") {
    /** Seconds to wait when Telegram rate-limits us (FLOOD_WAIT_x), else null. */
    val floodWaitSeconds: Int?
        get() = TransferLogic.floodWaitSeconds(message)
}

/**
 * Thin coroutine wrapper over the TDLib Java client.
 * One instance per login session; after AuthorizationStateClosed it must be discarded.
 */
class TdClient private constructor(
    private val client: Client,
    private val updatesFlow: MutableSharedFlow<TdApi.Update>,
) {
    val updates: SharedFlow<TdApi.Update> = updatesFlow.asSharedFlow()

    suspend fun <T : TdApi.Object> send(function: TdApi.Function<T>): T =
        suspendCancellableCoroutine { cont ->
            client.send(function) { result ->
                // The caller may have been cancelled (pause/cancel/reset);
                // resuming a dead continuation must never crash the handler.
                if (!cont.isActive) return@send
                when (result) {
                    is TdApi.Error -> cont.resumeWithException(
                        TdException(result.code, result.message ?: "TDLib error"),
                    )
                    else -> {
                        @Suppress("UNCHECKED_CAST")
                        cont.resume(result as T)
                    }
                }
            }
        }

    fun sendAsync(function: TdApi.Function<*>) {
        client.send(function) { /* fire and forget; errors surface via updates/state */ }
    }

    companion object {
        /**
         * Creates a client. Throws UnsatisfiedLinkError when libtdjni.so is missing
         * (e.g. a locally assembled APK without the CI-built native library) —
         * callers must surface that instead of crashing.
         *
         * The updates flow is created before the client so an authorization update
         * fired immediately by TDLib can never be lost to an uninitialized holder.
         */
        fun create(): TdClient {
            val flow = MutableSharedFlow<TdApi.Update>(extraBufferCapacity = 1024)
            val client = Client.create(
                { obj -> if (obj is TdApi.Update) flow.tryEmit(obj) },
                { e -> Diagnostics.log("tdlib", "handler exception: ${e.message}") },
                null,
            )
            return TdClient(client, flow)
        }
    }
}

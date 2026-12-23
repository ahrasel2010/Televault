package app.televault.td

import org.drinkless.tdlib.TdApi

/** App-level view of TDLib authorization. UI renders exactly one of these. */
sealed interface AuthState {
    data object Starting : AuthState
    data object WaitTdlibParameters : AuthState
    data object WaitPhoneNumber : AuthState

    /**
     * Waiting for the login code. Carries everything TDLib told us in
     * AuthenticationCodeInfo — where the code went ([codeKind]), how
     * the NEXT code would arrive ([nextCodeKind], null when Telegram
     * offers no resend at all) and when resend unlocks
     * ([resendAvailableAtMs]). Before 1.0.3 nextType/timeout were
     * dropped, Resend was always tappable, and tapping it early
     * showed the raw "[400] Authentication code can't be resend".
     */
    data class WaitCode(
        val phoneMasked: String,
        val codeKind: String,
        val nextCodeKind: String?,
        val codeLength: Int,
        val timeoutSeconds: Int,
        val resendAvailableAtMs: Long,
    ) : AuthState

    data class WaitPassword(
        val hint: String,
        val hasRecoveryEmail: Boolean = false,
        val recoveryEmailPattern: String = "",
    ) : AuthState

    /** States Phase 0 does not handle (new-account registration, email login, QR, Premium). */
    data class Unsupported(val description: String) : AuthState
    data object Ready : AuthState
    data object LoggingOut : AuthState
    data object Closing : AuthState
    data object Closed : AuthState
}

object AuthStateMapper {
    fun map(
        state: TdApi.AuthorizationState,
        nowMs: Long = System.currentTimeMillis(),
    ): AuthState = when (state) {
        is TdApi.AuthorizationStateWaitTdlibParameters -> AuthState.WaitTdlibParameters
        is TdApi.AuthorizationStateWaitPhoneNumber -> AuthState.WaitPhoneNumber
        is TdApi.AuthorizationStateWaitCode -> AuthState.WaitCode(
            phoneMasked = app.televault.core.Redactor.maskPhone(state.codeInfo.phoneNumber ?: ""),
            codeKind = AuthCodeLogic.kindOf(state.codeInfo.type),
            nextCodeKind = state.codeInfo.nextType?.let { AuthCodeLogic.kindOf(it) },
            codeLength = AuthCodeLogic.lengthOf(state.codeInfo.type),
            timeoutSeconds = state.codeInfo.timeout.coerceAtLeast(0),
            // timeout is "time left before the code should be
            // re-sent", so the unlock moment is now + timeout —
            // also correct when the process restarted mid-login and
            // TDLib re-emits the state with the remaining time.
            resendAvailableAtMs = nowMs +
                state.codeInfo.timeout.coerceAtLeast(0) * 1000L,
        )
        is TdApi.AuthorizationStateWaitPassword -> AuthState.WaitPassword(
            hint = state.passwordHint ?: "",
            hasRecoveryEmail = state.hasRecoveryEmailAddress,
            recoveryEmailPattern = state.recoveryEmailAddressPattern ?: "",
        )
        is TdApi.AuthorizationStateReady -> AuthState.Ready
        is TdApi.AuthorizationStateLoggingOut -> AuthState.LoggingOut
        is TdApi.AuthorizationStateClosing -> AuthState.Closing
        is TdApi.AuthorizationStateClosed -> AuthState.Closed
        is TdApi.AuthorizationStateWaitRegistration -> AuthState.Unsupported(
            "This phone number has no Telegram account yet. " +
                "Create the account in the official Telegram app first, then log in here.",
        )
        is TdApi.AuthorizationStateWaitEmailAddress,
        is TdApi.AuthorizationStateWaitEmailCode -> AuthState.Unsupported(
            "Telegram is asking for email login, which TeleVault does not support. " +
                "Log in with phone number in the official app once, then try again.",
        )
        is TdApi.AuthorizationStateWaitOtherDeviceConfirmation -> AuthState.Unsupported(
            "Telegram wants QR confirmation from another device, which TeleVault does not support.",
        )
        is TdApi.AuthorizationStateWaitPremiumPurchase -> AuthState.Unsupported(
            "Telegram is asking for a Premium purchase to continue; TeleVault cannot handle that.",
        )
        else -> AuthState.Unsupported("Unknown authorization state: ${state.javaClass.simpleName}")
    }
}

/**
 * Pure wording/rules for the login-code step, kept out of the UI so
 * they are unit-testable. The screen must never show a raw TDLib
 * "[400] …" error or offer a Resend Telegram will refuse.
 */
object AuthCodeLogic {
    const val KIND_TELEGRAM = "telegram"
    const val KIND_SMS = "sms"
    const val KIND_CALL = "call"
    const val KIND_FLASH_CALL = "flashCall"
    const val KIND_MISSED_CALL = "missedCall"
    const val KIND_FRAGMENT = "fragment"
    const val KIND_FIREBASE = "firebase"
    const val KIND_SMS_WORD = "smsWord"
    const val KIND_SMS_PHRASE = "smsPhrase"
    const val KIND_OTHER = "other"

    fun kindOf(type: TdApi.AuthenticationCodeType?): String = when (type) {
        is TdApi.AuthenticationCodeTypeTelegramMessage -> KIND_TELEGRAM
        is TdApi.AuthenticationCodeTypeSms -> KIND_SMS
        is TdApi.AuthenticationCodeTypeCall -> KIND_CALL
        is TdApi.AuthenticationCodeTypeFlashCall -> KIND_FLASH_CALL
        is TdApi.AuthenticationCodeTypeMissedCall -> KIND_MISSED_CALL
        is TdApi.AuthenticationCodeTypeFragment -> KIND_FRAGMENT
        is TdApi.AuthenticationCodeTypeFirebaseAndroid,
        is TdApi.AuthenticationCodeTypeFirebaseIos -> KIND_FIREBASE
        is TdApi.AuthenticationCodeTypeSmsWord -> KIND_SMS_WORD
        is TdApi.AuthenticationCodeTypeSmsPhrase -> KIND_SMS_PHRASE
        else -> KIND_OTHER
    }

    /** Expected code length, 0 when TDLib does not say. */
    fun lengthOf(type: TdApi.AuthenticationCodeType?): Int = when (type) {
        is TdApi.AuthenticationCodeTypeTelegramMessage -> type.length
        is TdApi.AuthenticationCodeTypeSms -> type.length
        is TdApi.AuthenticationCodeTypeCall -> type.length
        is TdApi.AuthenticationCodeTypeMissedCall -> type.length
        is TdApi.AuthenticationCodeTypeFragment -> type.length
        is TdApi.AuthenticationCodeTypeFirebaseAndroid -> type.length
        is TdApi.AuthenticationCodeTypeFirebaseIos -> type.length
        else -> 0
    }.coerceAtLeast(0)

    /** Where the current code went, in words a first-time user can act on. */
    fun destinationText(kind: String, phoneMasked: String): String = when (kind) {
        KIND_TELEGRAM ->
            "Telegram sent the code inside the Telegram app for $phoneMasked — " +
                "open Telegram and look at the official \"Telegram\" chat (777000). " +
                "It is not an SMS."
        KIND_SMS -> "Telegram sent the code by SMS to $phoneMasked."
        KIND_CALL ->
            "Telegram will call $phoneMasked and speak the code. Answer the call and note it down."
        KIND_FLASH_CALL ->
            "Telegram is verifying $phoneMasked with a flash call — you may not need to type a code."
        KIND_MISSED_CALL ->
            "Telegram will place a missed call to $phoneMasked; the code is part of the calling number."
        KIND_FRAGMENT ->
            "Telegram sent the code via Fragment for $phoneMasked. Open the Fragment link/message to see it."
        KIND_SMS_WORD, KIND_SMS_PHRASE ->
            "Telegram sent the code by SMS to $phoneMasked."
        else -> "Telegram sent a code for $phoneMasked."
    }

    /** Short name of a delivery method, for the resend button. */
    fun methodName(kind: String): String = when (kind) {
        KIND_TELEGRAM -> "in the Telegram app"
        KIND_SMS, KIND_SMS_WORD, KIND_SMS_PHRASE -> "by SMS"
        KIND_CALL -> "by phone call"
        KIND_FLASH_CALL -> "by flash call"
        KIND_MISSED_CALL -> "by missed call"
        KIND_FRAGMENT -> "via Fragment"
        else -> ""
    }

    fun formatCountdown(totalSeconds: Int): String {
        val s = totalSeconds.coerceAtLeast(0)
        return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
    }

    /** Human wait for flood limits: "45 seconds", "3 minutes", "1 hour 5 minutes". */
    fun formatWait(totalSeconds: Int): String {
        val s = totalSeconds.coerceAtLeast(0)
        return when {
            s < 60 -> "$s seconds"
            s < 3600 -> {
                val m = s / 60
                val r = s % 60
                if (r == 0) "$m minutes" else "$m minutes $r seconds"
            }
            else -> {
                val h = s / 3600
                val m = (s % 3600) / 60
                if (m == 0) "$h hours" else "$h hours $m minutes"
            }
        }
    }

    /**
     * Resend button label, or null when Telegram offers no resend
     * (nextType was null) and the button must not be shown at all.
     */
    fun resendLabel(nextCodeKind: String?, remainingSeconds: Int): String? {
        if (nextCodeKind == null) return null
        if (remainingSeconds > 0) return "Resend in ${formatCountdown(remainingSeconds)}"
        val method = methodName(nextCodeKind)
        return if (method.isBlank()) "Resend code" else "Resend code $method"
    }

    /** Seconds until resend unlocks (ceil, so 0 means really unlocked). */
    fun remainingSeconds(resendAvailableAtMs: Long, nowMs: Long): Int {
        val diff = resendAvailableAtMs - nowMs
        if (diff <= 0) return 0
        return ((diff + 999) / 1000).toInt()
    }

    /**
     * Friendly auth error. [rawMessage] is TdException's "[400] …"
     * text; the bracket code never reaches the user. Unknown errors
     * keep Telegram's own words (minus the code) so the cause is
     * still visible, and the full raw text stays in diagnostics.
     */
    fun friendlyError(rawMessage: String?, floodWaitSeconds: Int?): String {
        if (floodWaitSeconds != null) {
            return "Telegram is rate-limiting login attempts. " +
                "Wait ${formatWait(floodWaitSeconds)}, then try again. " +
                "Asking again sooner makes the wait longer."
        }
        val msg = (rawMessage ?: "")
            .replace(Regex("^\\[\\d+]\\s*"), "")
            .trim()
        val upper = msg.uppercase()
        return when {
            upper.contains("CAN'T BE RESEND") ||
                upper.contains("CANNOT BE RESENT") ||
                upper.contains("CAN'T BE RESENT") ->
                "Telegram won't send a new code yet. Use the code already sent, " +
                    "or wait for the resend countdown to finish."
            upper.contains("PHONE_CODE_INVALID") ->
                "Wrong code. Check the latest code Telegram sent and try again — " +
                    "older codes stop working once a new one is sent."
            upper.contains("PHONE_CODE_EXPIRED") ->
                "That code has expired. Resend a new code when the button unlocks, " +
                    "or start over with the number."
            upper.contains("PHONE_CODE_EMPTY") ->
                "Enter the code Telegram sent first."
            upper.contains("PHONE_NUMBER_INVALID") ->
                "That phone number looks wrong. Use full international format, " +
                    "e.g. +8801XXXXXXXXX, and check the number is the one on the Telegram account."
            upper.contains("PHONE_NUMBER_BANNED") ->
                "Telegram has banned this phone number, so it cannot log in."
            upper.contains("PHONE_NUMBER_FLOOD") ->
                "Too many login attempts for this number. Wait a while before trying again."
            upper.contains("PASSWORD_HASH_INVALID") ->
                "Wrong two-step verification password. Try again, or recover it in " +
                    "the official Telegram app (Settings → Privacy and Security → " +
                    "Two-Step Verification)."
            upper.contains("API_ID_INVALID") ->
                "Telegram rejected the api_id/api_hash. Reset setup and re-check " +
                    "them at my.telegram.org."
            upper.contains("AUTH_RESTART") ->
                "Telegram restarted the login. Enter your phone number again."
            msg.isBlank() ->
                "Telegram could not do that. Check your connection and try again."
            else -> "Telegram said: $msg"
        }
    }
}

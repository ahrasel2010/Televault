package app.televault.td

import org.drinkless.tdlib.TdApi

/** App-level view of TDLib authorization. UI renders exactly one of these. */
sealed interface AuthState {
    data object Starting : AuthState
    data object WaitTdlibParameters : AuthState
    data object WaitPhoneNumber : AuthState
    data class WaitCode(val phoneMasked: String, val codeType: String, val timeoutSeconds: Int) : AuthState
    data class WaitPassword(val hint: String) : AuthState
    /** States Phase 0 does not handle (new-account registration, email login, QR, Premium). */
    data class Unsupported(val description: String) : AuthState
    data object Ready : AuthState
    data object LoggingOut : AuthState
    data object Closing : AuthState
    data object Closed : AuthState
}

object AuthStateMapper {
    fun map(state: TdApi.AuthorizationState): AuthState = when (state) {
        is TdApi.AuthorizationStateWaitTdlibParameters -> AuthState.WaitTdlibParameters
        is TdApi.AuthorizationStateWaitPhoneNumber -> AuthState.WaitPhoneNumber
        is TdApi.AuthorizationStateWaitCode -> AuthState.WaitCode(
            phoneMasked = app.televault.core.Redactor.maskPhone(state.codeInfo.phoneNumber ?: ""),
            codeType = describeCodeType(state.codeInfo.type),
            timeoutSeconds = state.codeInfo.timeout,
        )
        is TdApi.AuthorizationStateWaitPassword ->
            AuthState.WaitPassword(hint = state.passwordHint ?: "")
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
            "Telegram is asking for email login, which Phase 0 does not support. " +
                "Log in with phone number in the official app once, then try again.",
        )
        is TdApi.AuthorizationStateWaitOtherDeviceConfirmation -> AuthState.Unsupported(
            "Telegram wants QR confirmation from another device, which Phase 0 does not support.",
        )
        is TdApi.AuthorizationStateWaitPremiumPurchase -> AuthState.Unsupported(
            "Telegram is asking for a Premium purchase to continue; Phase 0 cannot handle that.",
        )
        else -> AuthState.Unsupported("Unknown authorization state: ${state.javaClass.simpleName}")
    }

    fun describeCodeType(type: TdApi.AuthenticationCodeType?): String = when (type) {
        is TdApi.AuthenticationCodeTypeTelegramMessage -> "Code sent inside Telegram app"
        is TdApi.AuthenticationCodeTypeSms -> "Code sent by SMS"
        is TdApi.AuthenticationCodeTypeCall -> "Code will be spoken in a phone call"
        is TdApi.AuthenticationCodeTypeFlashCall -> "Flash call verification"
        is TdApi.AuthenticationCodeTypeMissedCall -> "Missed call verification"
        is TdApi.AuthenticationCodeTypeFragment -> "Code sent via Fragment"
        is TdApi.AuthenticationCodeTypeFirebaseAndroid,
        is TdApi.AuthenticationCodeTypeFirebaseIos -> "Firebase verification"
        else -> "Code sent by Telegram"
    }
}

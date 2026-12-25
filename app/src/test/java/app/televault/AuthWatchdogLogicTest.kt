package app.televault

import app.televault.td.AuthState
import app.televault.td.AuthWatchdogLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthWatchdogLogicTest {

    @Test
    fun connectingStatesAreStartingAndWaitParameters() {
        assertTrue(AuthWatchdogLogic.isConnecting(AuthState.Starting))
        assertTrue(
            AuthWatchdogLogic.isConnecting(AuthState.WaitTdlibParameters),
        )
        assertFalse(AuthWatchdogLogic.isConnecting(AuthState.Ready))
        assertFalse(
            AuthWatchdogLogic.isConnecting(AuthState.WaitPhoneNumber),
        )
        assertFalse(AuthWatchdogLogic.isConnecting(AuthState.Closed))
    }

    @Test
    fun waitsBeforeTimeout() {
        assertEquals(
            AuthWatchdogLogic.Decision.Wait,
            AuthWatchdogLogic.decide(
                AuthWatchdogLogic.TIMEOUT_MS - 1, 0, AuthState.Starting,
            ),
        )
    }

    @Test
    fun firstTimeoutAutoRetriesOnce() {
        assertEquals(
            AuthWatchdogLogic.Decision.AutoRetry,
            AuthWatchdogLogic.decide(
                AuthWatchdogLogic.TIMEOUT_MS, 0,
                AuthState.WaitTdlibParameters,
            ),
        )
    }

    @Test
    fun secondTimeoutGivesUpVisibly() {
        assertEquals(
            AuthWatchdogLogic.Decision.GiveUp,
            AuthWatchdogLogic.decide(
                AuthWatchdogLogic.TIMEOUT_MS, 1, AuthState.Starting,
            ),
        )
        assertEquals(
            AuthWatchdogLogic.Decision.GiveUp,
            AuthWatchdogLogic.decide(
                AuthWatchdogLogic.TIMEOUT_MS * 4, 1, AuthState.Starting,
            ),
        )
    }

    @Test
    fun readyNeverTriggersWatchdog() {
        assertEquals(
            AuthWatchdogLogic.Decision.Wait,
            AuthWatchdogLogic.decide(
                AuthWatchdogLogic.TIMEOUT_MS * 10, 0, AuthState.Ready,
            ),
        )
    }

    @Test
    fun switchingNamesTheTargetAndNeverClaimsSuccessEarly() {
        assertEquals(
            "Switching to Rahim…",
            AuthWatchdogLogic.switchingText("Rahim"),
        )
        assertEquals(
            "Switching account…",
            AuthWatchdogLogic.switchingText(""),
        )
        assertEquals(
            "Switched to Rahim.",
            AuthWatchdogLogic.switchedText("Rahim"),
        )
    }

    @Test
    fun connectingTextNamesAccountAndStuckState() {
        assertTrue(
            AuthWatchdogLogic.connectingText("Rahim", stuck = false)
                .startsWith("Connecting to Rahim…"),
        )
        assertTrue(
            AuthWatchdogLogic.connectingText("Rahim", stuck = true)
                .contains("tap Retry"),
        )
        assertTrue(
            AuthWatchdogLogic.stuckError(null).contains("tap Retry"),
        )
    }

    @Test
    fun profileShowsStoredNameWhileConnecting() {
        assertEquals(
            "Rahim",
            AuthWatchdogLogic.profileTitle(null, "Rahim"),
        )
        assertEquals(
            "Karim",
            AuthWatchdogLogic.profileTitle("Karim", "Rahim"),
        )
        assertEquals(
            "Telegram account",
            AuthWatchdogLogic.profileTitle(null, null),
        )
        assertEquals(
            "Connecting…",
            AuthWatchdogLogic.profileSubtitle(null, null, stuck = false),
        )
        assertTrue(
            AuthWatchdogLogic.profileSubtitle(null, null, stuck = true)
                .contains("Retry"),
        )
        assertEquals(
            "Free account · 2 GB per file",
            AuthWatchdogLogic.profileSubtitle("Rahim", false, stuck = false),
        )
    }
}

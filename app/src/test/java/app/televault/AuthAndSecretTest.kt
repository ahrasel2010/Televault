package app.televault

import app.televault.data.ApiCredentials
import app.televault.data.SecretCrypto
import app.televault.td.AuthCodeLogic
import app.televault.td.AuthState
import app.televault.td.AuthStateMapper
import org.drinkless.tdlib.TdApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.KeyGenerator
import javax.crypto.spec.SecretKeySpec

class AuthStateMapperTest {
    @Test
    fun mapsMainStates() {
        assertEquals(
            AuthState.WaitTdlibParameters,
            AuthStateMapper.map(TdApi.AuthorizationStateWaitTdlibParameters()),
        )
        assertEquals(
            AuthState.WaitPhoneNumber,
            AuthStateMapper.map(TdApi.AuthorizationStateWaitPhoneNumber()),
        )
        assertEquals(AuthState.Ready, AuthStateMapper.map(TdApi.AuthorizationStateReady()))
        assertEquals(AuthState.Closed, AuthStateMapper.map(TdApi.AuthorizationStateClosed()))
        assertEquals(
            AuthState.LoggingOut,
            AuthStateMapper.map(TdApi.AuthorizationStateLoggingOut()),
        )
    }

    @Test
    fun mapsWaitCodeWithMaskedPhone() {
        val info = TdApi.AuthenticationCodeInfo(
            "+8801712345678",
            TdApi.AuthenticationCodeTypeTelegramMessage(5),
            null,
            60,
        )
        val mapped = AuthStateMapper.map(
            TdApi.AuthorizationStateWaitCode(info), nowMs = 1_000_000L,
        )
        assertTrue(mapped is AuthState.WaitCode)
        mapped as AuthState.WaitCode
        assertTrue(!mapped.phoneMasked.contains("1712345678"))
        assertEquals(60, mapped.timeoutSeconds)
        assertEquals(AuthCodeLogic.KIND_TELEGRAM, mapped.codeKind)
        assertEquals(5, mapped.codeLength)
        // nextType null: Telegram offers no resend at all.
        assertNull(mapped.nextCodeKind)
        assertEquals(1_060_000L, mapped.resendAvailableAtMs)
    }

    @Test
    fun mapsWaitCodeNextTypeForResend() {
        val info = TdApi.AuthenticationCodeInfo(
            "+8801712345678",
            TdApi.AuthenticationCodeTypeTelegramMessage(5),
            TdApi.AuthenticationCodeTypeSms(5),
            45,
        )
        val mapped = AuthStateMapper.map(
            TdApi.AuthorizationStateWaitCode(info), nowMs = 0L,
        ) as AuthState.WaitCode
        assertEquals(AuthCodeLogic.KIND_SMS, mapped.nextCodeKind)
        assertEquals(45_000L, mapped.resendAvailableAtMs)
    }

    @Test
    fun resendLabelCountsDownThenNamesMethod() {
        assertNull(AuthCodeLogic.resendLabel(null, 0))
        assertNull(AuthCodeLogic.resendLabel(null, 30))
        assertEquals(
            "Resend in 0:45",
            AuthCodeLogic.resendLabel(AuthCodeLogic.KIND_SMS, 45),
        )
        assertEquals(
            "Resend in 1:05",
            AuthCodeLogic.resendLabel(AuthCodeLogic.KIND_SMS, 65),
        )
        assertEquals(
            "Resend code by SMS",
            AuthCodeLogic.resendLabel(AuthCodeLogic.KIND_SMS, 0),
        )
        assertEquals(
            "Resend code in the Telegram app",
            AuthCodeLogic.resendLabel(AuthCodeLogic.KIND_TELEGRAM, 0),
        )
    }

    @Test
    fun remainingSecondsCeilsToZeroOnlyWhenUnlocked() {
        assertEquals(45, AuthCodeLogic.remainingSeconds(45_000L, 0L))
        assertEquals(1, AuthCodeLogic.remainingSeconds(45_000L, 44_500L))
        assertEquals(0, AuthCodeLogic.remainingSeconds(45_000L, 45_000L))
        assertEquals(0, AuthCodeLogic.remainingSeconds(45_000L, 99_000L))
    }

    @Test
    fun destinationTextNamesTelegramChat() {
        val text = AuthCodeLogic.destinationText(
            AuthCodeLogic.KIND_TELEGRAM, "+880****79",
        )
        assertTrue(text.contains("777000"))
        assertTrue(text.contains("not an SMS"))
        assertTrue(
            AuthCodeLogic.destinationText(AuthCodeLogic.KIND_SMS, "+880****79")
                .contains("SMS"),
        )
    }

    @Test
    fun friendlyErrorNeverShowsRawCode() {
        val cantResend = AuthCodeLogic.friendlyError(
            "[400] Authentication code can't be resend", null,
        )
        assertFalse(cantResend.contains("[400]"))
        assertTrue(cantResend.contains("won't send a new code yet"))
        assertTrue(
            AuthCodeLogic.friendlyError("[400] PHONE_CODE_INVALID", null)
                .contains("Wrong code"),
        )
        assertTrue(
            AuthCodeLogic.friendlyError("[400] PHONE_CODE_EXPIRED", null)
                .contains("expired"),
        )
        val flood = AuthCodeLogic.friendlyError("[420] FLOOD_WAIT_125", 125)
        assertTrue(flood.contains("2 minutes 5 seconds"))
        assertFalse(flood.contains("FLOOD_WAIT"))
        val unknown = AuthCodeLogic.friendlyError("[400] SOMETHING_NEW", null)
        assertFalse(unknown.contains("[400]"))
        assertTrue(unknown.contains("SOMETHING_NEW"))
    }

    @Test
    fun formatWaitReadsNaturally() {
        assertEquals("45 seconds", AuthCodeLogic.formatWait(45))
        assertEquals("3 minutes", AuthCodeLogic.formatWait(180))
        assertEquals("1 hours 5 minutes", AuthCodeLogic.formatWait(3900))
    }

    @Test
    fun mapsWaitPasswordHint() {
        val mapped = AuthStateMapper.map(
            TdApi.AuthorizationStateWaitPassword("my hint", true, false, "a***@x.com"),
        )
        assertEquals(
            AuthState.WaitPassword("my hint", true, "a***@x.com"), mapped,
        )
    }

    @Test
    fun unsupportedStatesExplain() {
        val mapped = AuthStateMapper.map(
            TdApi.AuthorizationStateWaitRegistration(
                TdApi.TermsOfService(TdApi.FormattedText("", emptyArray()), 0, false),
            ),
        )
        assertTrue(mapped is AuthState.Unsupported)
    }
}

class ApiCredentialsTest {
    private val goodHash = "0123456789abcdef0123456789abcdef"

    @Test
    fun acceptsValid() {
        assertNull(ApiCredentials.validate("12345678", goodHash))
        assertNull(ApiCredentials.validate(" 12345678 ", " $goodHash "))
    }

    @Test
    fun rejectsInvalid() {
        assertNotNull(ApiCredentials.validate("", goodHash))
        assertNotNull(ApiCredentials.validate("abc", goodHash))
        assertNotNull(ApiCredentials.validate("-5", goodHash))
        assertNotNull(ApiCredentials.validate("123", "short"))
        assertNotNull(ApiCredentials.validate("123", "z".repeat(32)))
    }

    @Test
    fun pasteCleaningKeepsOnlyUsableCharacters() {
        assertEquals("12345678", ApiCredentials.cleanApiIdInput(" api_id: 12345678 "))
        assertEquals(goodHash, ApiCredentials.cleanApiHashInput("API_HASH = " + goodHash.uppercase() + " extra"))
        assertEquals(32, ApiCredentials.cleanApiHashInput(goodHash + goodHash).length)
    }

    @Test
    fun parseNormalizes() {
        val creds = ApiCredentials.parse(" 42 ", goodHash.uppercase())
        assertEquals(42, creds.apiId)
        assertEquals(goodHash, creds.apiHash)
    }
}

class SecretCryptoTest {
    private fun key(): SecretKeySpec {
        val generator = KeyGenerator.getInstance("AES")
        generator.init(256)
        return SecretKeySpec(generator.generateKey().encoded, "AES")
    }

    @Test
    fun encryptDecryptRoundTrip() {
        val key = key()
        val plaintext = "super-secret-api-hash".toByteArray()
        val blob = SecretCrypto.encrypt(key, plaintext)
        assertTrue(!blob.contentEquals(plaintext))
        assertEquals(
            "super-secret-api-hash",
            SecretCrypto.decrypt(key, blob).toString(Charsets.UTF_8),
        )
    }

    @Test
    fun tamperedCiphertextFails() {
        val key = key()
        val blob = SecretCrypto.encrypt(key, "data".toByteArray())
        blob[blob.lastIndex] = (blob[blob.lastIndex] + 1).toByte()
        var threw = false
        try {
            SecretCrypto.decrypt(key, blob)
        } catch (e: Exception) {
            threw = true
        }
        assertTrue("GCM must reject tampered ciphertext", threw)
    }

    @Test
    fun differentIvEachTime() {
        val key = key()
        val a = SecretCrypto.encrypt(key, "same".toByteArray())
        val b = SecretCrypto.encrypt(key, "same".toByteArray())
        assertTrue(!a.contentEquals(b))
    }
}

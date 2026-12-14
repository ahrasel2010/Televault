package app.televault

import app.televault.data.ApiCredentials
import app.televault.data.SecretCrypto
import app.televault.td.AuthState
import app.televault.td.AuthStateMapper
import org.drinkless.tdlib.TdApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        val mapped = AuthStateMapper.map(TdApi.AuthorizationStateWaitCode(info))
        assertTrue(mapped is AuthState.WaitCode)
        mapped as AuthState.WaitCode
        assertTrue(!mapped.phoneMasked.contains("1712345678"))
        assertEquals(60, mapped.timeoutSeconds)
    }

    @Test
    fun mapsWaitPasswordHint() {
        val mapped = AuthStateMapper.map(
            TdApi.AuthorizationStateWaitPassword("my hint", false, false, ""),
        )
        assertEquals(AuthState.WaitPassword("my hint"), mapped)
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

package jp.co.soramitsu.backup.file

import com.yubico.yubikit.fido.client.WebAuthnClient
import com.yubico.yubikit.fido.client.clientdata.ClientDataProvider
import com.yubico.yubikit.fido.webauthn.AuthenticatorAssertionResponse
import com.yubico.yubikit.fido.webauthn.AuthenticatorAttestationResponse
import com.yubico.yubikit.fido.webauthn.AuthenticatorData
import com.yubico.yubikit.fido.webauthn.ClientExtensionResults
import com.yubico.yubikit.fido.webauthn.PublicKeyCredential
import com.yubico.yubikit.fido.webauthn.PublicKeyCredentialCreationOptions
import com.yubico.yubikit.fido.webauthn.PublicKeyCredentialRequestOptions
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.security.MessageDigest

class WalletBackupFidoTest {
    private val rp = "android-backup.fearlesswallet.invalid"
    private val rpHash = MessageDigest.getInstance("SHA-256").digest(rp.toByteArray())
    private val salt = ByteArray(32) { 9 }
    private val id = byteArrayOf(7)
    private val pin = "123456".toCharArray()
    private val secret = ByteArray(32) { 4 }

    private fun assertion(
        rawId: ByteArray = id,
        flags: Byte = 5,
        result: ByteArray = secret
    ): PublicKeyCredential {
        val data = rpHash + byteArrayOf(flags, 0, 0, 0, 0)
        val response = AuthenticatorAssertionResponse(byteArrayOf(), data, byteArrayOf(1), null)
        val outputs = ClientExtensionResults().apply {
            add { mapOf("prf" to mapOf("results" to mapOf("first" to result))) }
        }
        return PublicKeyCredential(rawId, response, outputs)
    }

    private fun registration(enabled: Boolean): PublicKeyCredential {
        val auth = mock<AuthenticatorData>()
        whenever(auth.isUv).thenReturn(true)
        whenever(auth.isUp).thenReturn(true)
        whenever(auth.rpIdHash).thenReturn(rpHash)
        val response = mock<AuthenticatorAttestationResponse>()
        whenever(response.authenticatorData).thenReturn(auth)
        val outputs = ClientExtensionResults().apply { add { mapOf("prf" to mapOf("enabled" to enabled)) } }
        return PublicKeyCredential(id, response, outputs)
    }

    @Test fun enrollmentExcludesPriorKeyAndVerifiesResultWithNewChallenge() {
        val client = mock<WebAuthnClient>()
        val registered = registration(true)
        whenever(client.makeCredential(any(), any(), eq(rp), eq(pin), isNull(), isNull())).thenReturn(registered)
        whenever(client.getAssertion(any(), any(), eq(rp), eq(pin), isNull())).thenReturn(assertion())
        val previous = byteArrayOf(3)
        val enrolled = WalletBackupFido.enroll(client, salt, listOf(previous), pin)
        assertArrayEquals(id, enrolled.credentialId)
        assertArrayEquals(secret, enrolled.secret)
        val make = argumentCaptor<PublicKeyCredentialCreationOptions>()
        val read = argumentCaptor<PublicKeyCredentialRequestOptions>()
        val makeData = argumentCaptor<ClientDataProvider>()
        val readData = argumentCaptor<ClientDataProvider>()
        verify(client).makeCredential(makeData.capture(), make.capture(), eq(rp), eq(pin), isNull(), isNull())
        verify(client).getAssertion(readData.capture(), read.capture(), eq(rp), eq(pin), isNull())
        assertArrayEquals(previous, make.firstValue.excludeCredentials.single().id)
        assertArrayEquals(id, read.firstValue.allowCredentials.single().id)
        assertEquals("required", read.firstValue.userVerification)
        assertEquals("required", make.firstValue.authenticatorSelection?.userVerification)
        assertFalse(makeData.firstValue.clientDataJson.contentEquals(readData.firstValue.clientDataJson))
        enrolled.close()
        assertArrayEquals(ByteArray(32), enrolled.secret)
    }

    @Test fun rejectsUnsupportedRegistrationOrExistingCredential() {
        val client = mock<WebAuthnClient>()
        val unsupported = registration(false)
        val supported = registration(true)
        whenever(client.makeCredential(any(), any(), eq(rp), eq(pin), isNull(), isNull())).thenReturn(unsupported, supported)
        assertThrows(Exception::class.java) { WalletBackupFido.enroll(client, salt, emptyList(), pin) }
        assertThrows(Exception::class.java) { WalletBackupFido.enroll(client, salt, listOf(id), pin) }
    }

    @Test fun rejectsUnrecognizedKeyUnverifiedUserAndWrongLengthPrf() {
        val client = mock<WebAuthnClient>()
        whenever(client.getAssertion(any(), any(), eq(rp), eq(pin), isNull()))
            .thenReturn(assertion(byteArrayOf(42)), assertion(flags = 1), assertion(result = ByteArray(0)))
        repeat(3) {
            assertThrows(Exception::class.java) { WalletBackupFido.unlock(client, salt, listOf(id), pin) }
        }
    }
}

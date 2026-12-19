package jp.co.soramitsu.backup.file

import android.app.Activity
import android.content.Context
import android.nfc.NfcAdapter
import android.nfc.tech.IsoDep
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.yubico.yubikit.core.Transport
import com.yubico.yubikit.core.smartcard.SmartCardConnection
import com.yubico.yubikit.fido.client.Ctap2Client
import com.yubico.yubikit.fido.client.WebAuthnClient
import com.yubico.yubikit.fido.client.clientdata.ClientDataProvider
import com.yubico.yubikit.fido.ctap.Ctap2Session
import com.yubico.yubikit.fido.webauthn.AuthenticatorAssertionResponse
import com.yubico.yubikit.fido.webauthn.AuthenticatorAttestationResponse
import com.yubico.yubikit.fido.webauthn.AuthenticatorData
import com.yubico.yubikit.fido.webauthn.AuthenticatorSelectionCriteria
import com.yubico.yubikit.fido.webauthn.Extensions
import com.yubico.yubikit.fido.webauthn.PublicKeyCredential
import com.yubico.yubikit.fido.webauthn.PublicKeyCredentialCreationOptions
import com.yubico.yubikit.fido.webauthn.PublicKeyCredentialDescriptor
import com.yubico.yubikit.fido.webauthn.PublicKeyCredentialParameters
import com.yubico.yubikit.fido.webauthn.PublicKeyCredentialRequestOptions
import com.yubico.yubikit.fido.webauthn.PublicKeyCredentialRpEntity
import com.yubico.yubikit.fido.webauthn.PublicKeyCredentialUserEntity
import com.yubico.yubikit.fido.webauthn.SerializationType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.Closeable
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resumeWithException

private const val NFC_OPERATION_TIMEOUT_MS = 60_000L

/** Direct NFC reader for a physical, PRF-capable FIDO2 authenticator with user verification. */
object WalletBackupNfc {
    const val MAX_NEW_PIN_DIGITS = 63
    private const val TRANSCEIVE_TIMEOUT_MS = 10_000
    private val scanning = AtomicBoolean(false)

    class PinSetupRequired(val minimumLength: Int) : Exception()

    class KeyResult(val credentialId: ByteArray, val secret: ByteArray) : Closeable {
        override fun close() = secret.fill(0)
    }

    fun isAvailable(context: Context): Boolean = NfcAdapter.getDefaultAdapter(context)?.isEnabled == true

    suspend fun enroll(
        activity: Activity,
        salt: ByteArray,
        excluding: List<ByteArray>,
        pin: CharArray? = null,
        setNewPin: Boolean = false
    ): KeyResult = scan(activity, pin) { client, localPin, info ->
        WalletBackupFido.prepareEnrollmentPin(info.options, info.minPinLength, localPin, setNewPin, client::setPin)
        WalletBackupFido.enroll(client, salt, excluding, localPin)
    }

    suspend fun unlock(
        activity: Activity,
        salt: ByteArray,
        credentials: List<ByteArray>,
        pin: CharArray? = null
    ): KeyResult =
        scan(activity, pin) { client, localPin, _ -> WalletBackupFido.unlock(client, salt, credentials, localPin) }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun scan(
        activity: Activity,
        pin: CharArray?,
        operation: (Ctap2Client, CharArray?, Ctap2Session.InfoData) -> KeyResult
    ): KeyResult = withContext(Dispatchers.Main.immediate) {
        val adapter = requireNotNull(NfcAdapter.getDefaultAdapter(activity)) { "NFC is unavailable" }
        check(adapter.isEnabled) { "Turn on NFC" }
        val lifecycle = (activity as LifecycleOwner).lifecycle
        check(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        check(scanning.compareAndSet(false, true)) { "An NFC scan is in progress" }
        val connection = AtomicReference<IsoDep?>()
        var observer: LifecycleEventObserver? = null
        try {
            withTimeout(NFC_OPERATION_TIMEOUT_MS) {
                suspendCancellableCoroutine { pending ->
                    val stopped = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_PAUSE) pending.cancel(CancellationException("NFC scan closed"))
                    }
                    observer = stopped
                    lifecycle.addObserver(stopped)
                    val claimed = AtomicBoolean(false)
                    adapter.enableReaderMode(activity, { tag ->
                        if (!pending.isActive || !claimed.compareAndSet(false, true)) return@enableReaderMode
                        try {
                            val card = requireNotNull(IsoDep.get(tag)) { "Use an NFC FIDO2 security key" }
                            connection.set(card)
                            // A cancellation can close the session while discovery is being delivered.
                            card.use {
                                if (!pending.isActive) return@enableReaderMode
                                card.connect()
                                card.timeout = TRANSCEIVE_TIMEOUT_MS
                                Ctap2Session(NfcConnection(card)).use { session ->
                                    require("hmac-secret" in session.cachedInfo.extensions) { "Key does not support PRF" }
                                    Ctap2Client(session).use { client ->
                                        val localPin = pin?.copyOf()
                                        try {
                                            if (!pending.isActive) return@enableReaderMode
                                            val result = operation(client, localPin, session.cachedInfo)
                                            pending.resume(result) { _, cancelled, _ -> cancelled.close() }
                                        } finally {
                                            localPin?.fill('\u0000')
                                        }
                                    }
                                }
                            }
                        } catch (error: Exception) {
                            if (pending.isActive) pending.resumeWithException(error)
                        }
                    }, NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null)
                }
            }
        } finally {
            observer?.let(lifecycle::removeObserver)
            try {
                adapter.disableReaderMode(activity)
            } finally {
                runCatching { connection.getAndSet(null)?.close() }
                scanning.set(false)
            }
        }
    }

    private class NfcConnection(private val card: IsoDep) : SmartCardConnection {
        override fun getTransport() = Transport.NFC
        override fun getAtr(): ByteArray = card.historicalBytes ?: byteArrayOf()
        override fun isExtendedLengthApduSupported() = card.isExtendedLengthApduSupported
        override fun sendAndReceive(apdu: ByteArray): ByteArray = card.transceive(apdu)
        override fun close() = card.close()
    }
}

internal object WalletBackupFido {
    // Local-only relying party distinct from website logins. A backup file cannot specify its own RP or origin.
    private const val RP = "android-backup.fearlesswallet.invalid"
    private const val NAME = "Fearless Wallet Backup"
    private const val CHALLENGE_BYTES = 32
    private const val PRF_BYTES = 32
    private const val MAX_CREDENTIAL_ID_BYTES = 1023
    private const val MIN_NEW_PIN_DIGITS = 4
    private const val COSE_ES256 = -7
    private val random = SecureRandom()
    private val rpHash = MessageDigest.getInstance("SHA-256").digest(RP.toByteArray())
    private fun challenge() = ByteArray(CHALLENGE_BYTES).also(random::nextBytes)
    private fun encode(value: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(value)
    private fun descriptors(ids: List<ByteArray>) = ids.map {
        require(it.size in 1..MAX_CREDENTIAL_ID_BYTES)
        PublicKeyCredentialDescriptor("public-key", it, listOf("nfc"))
    }

    private fun clientData(type: String, challenge: ByteArray): ClientDataProvider {
        val json = """{"type":"webauthn.$type","challenge":"${encode(challenge)}","origin":"https://$RP","crossOrigin":false}"""
        return ClientDataProvider.fromClientDataJson(json.toByteArray())
    }

    fun prepareEnrollmentPin(
        options: Map<String, *>,
        minimumLength: Int,
        pin: CharArray?,
        setNewPin: Boolean,
        setPin: (CharArray) -> Unit
    ) {
        val needsPin = options["clientPin"] == false && options["uv"] != true && options["bioEnroll"] != true
        if (!needsPin) {
            check(!setNewPin) { "This key does not need a new PIN" }
            return
        }
        val minimum = maxOf(MIN_NEW_PIN_DIGITS, minimumLength)
        if (!setNewPin) throw WalletBackupNfc.PinSetupRequired(minimum)
        require(pin != null && pin.size in minimum..WalletBackupNfc.MAX_NEW_PIN_DIGITS && pin.all { it in '0'..'9' })
        setPin(pin)
    }

    fun enroll(
        client: WebAuthnClient,
        salt: ByteArray,
        excluding: List<ByteArray>,
        pin: CharArray?
    ): WalletBackupNfc.KeyResult {
        require(salt.size == PRF_BYTES && excluding.size < WalletBackupFile.MAX_KEYS)
        val challenge = challenge()
        val options = PublicKeyCredentialCreationOptions(
            PublicKeyCredentialRpEntity(NAME, RP),
            PublicKeyCredentialUserEntity(NAME, challenge(), NAME),
            challenge, listOf(PublicKeyCredentialParameters("public-key", COSE_ES256)), NFC_OPERATION_TIMEOUT_MS, descriptors(excluding),
            AuthenticatorSelectionCriteria("cross-platform", "discouraged", "required"), "none",
            Extensions.fromMap(mapOf("prf" to emptyMap<String, Any>()))
        )
        val registration = client.makeCredential(clientData("create", challenge), options, RP, pin, null, null)
        val auth = (registration.response as AuthenticatorAttestationResponse).authenticatorData
        verifyAuthenticator(auth)
        val id = registration.rawId
        require(id.size in 1..MAX_CREDENTIAL_ID_BYTES && excluding.none { it.contentEquals(id) })
        require(prf(registration)["enabled"] == true) { "Key did not enable PRF" }
        // Older authenticators can only evaluate the PRF in a separate assertion after registration.
        return unlock(client, salt, listOf(id), pin)
    }

    fun unlock(
        client: WebAuthnClient,
        salt: ByteArray,
        credentials: List<ByteArray>,
        pin: CharArray?
    ): WalletBackupNfc.KeyResult {
        require(salt.size == PRF_BYTES && credentials.size in 1..WalletBackupFile.MAX_KEYS)
        val challenge = challenge()
        val options = PublicKeyCredentialRequestOptions(
            challenge, NFC_OPERATION_TIMEOUT_MS, RP, descriptors(credentials), "required",
            Extensions.fromMap(mapOf("prf" to mapOf("eval" to mapOf("first" to encode(salt)))))
        )
        val assertion = client.getAssertion(clientData("get", challenge), options, RP, pin, null)
        val id = assertion.rawId
        require(credentials.any { it.contentEquals(id) }) { "Key is not enrolled in this file" }
        val authBytes = (assertion.response as AuthenticatorAssertionResponse).authenticatorData
        verifyAuthenticator(AuthenticatorData.parseFrom(ByteBuffer.wrap(authBytes)))
        val results = prf(assertion)["results"] as? Map<*, *>
        val secret = results?.get("first") as? ByteArray
        require(secret != null && secret.size == PRF_BYTES) { "Key did not produce a PRF result" }
        return WalletBackupNfc.KeyResult(id, secret)
    }

    private fun verifyAuthenticator(data: AuthenticatorData) {
        require(data.isUp && data.isUv && MessageDigest.isEqual(data.rpIdHash, rpHash)) {
            "Security key user verification failed"
        }
    }

    private fun prf(credential: PublicKeyCredential): Map<*, *> =
        credential.clientExtensionResults?.toMap(SerializationType.CBOR)?.get("prf") as? Map<*, *> ?: emptyMap<Any, Any>()
}

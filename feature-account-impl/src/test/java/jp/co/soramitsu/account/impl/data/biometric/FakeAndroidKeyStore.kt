package jp.co.soramitsu.account.impl.data.biometric

import android.security.keystore.KeyGenParameterSpec
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyPairGeneratorSpi
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import java.util.Date
import java.util.Enumeration

/** The part of the AndroidKeyStore provider that the biometric vault uses, with its keys in memory. */
@Suppress("DEPRECATION")
internal object FakeAndroidKeyStore : Provider("AndroidKeyStore", 1.0, "In-memory keys for tests") {
    val pairs: MutableMap<String, KeyPair> = linkedMapOf()

    /** Called after every change to [pairs]. */
    var onChange: () -> Unit = {}

    init {
        putService(object : Service(this, "KeyStore", "AndroidKeyStore", KeyStoreFake::class.java.name, null, null) {
            override fun newInstance(constructorParameter: Any?): Any = KeyStoreFake()
        })
        putService(object : Service(this, "KeyPairGenerator", "RSA", GeneratorFake::class.java.name, null, null) {
            override fun newInstance(constructorParameter: Any?): Any = GeneratorFake()
        })
    }

    private class GeneratorFake : KeyPairGeneratorSpi() {
        private lateinit var alias: String

        override fun initialize(keysize: Int, random: SecureRandom?) = error("The vault gives a key specification")

        override fun initialize(params: AlgorithmParameterSpec, random: SecureRandom?) {
            alias = (params as KeyGenParameterSpec).keystoreAlias
        }

        override fun generateKeyPair(): KeyPair {
            val software = Security.getProviders().first { it !== FakeAndroidKeyStore && it.getService("KeyPairGenerator", "RSA") != null }
            val pair = KeyPairGenerator.getInstance("RSA", software).apply { initialize(KEY_BITS) }.generateKeyPair()
            pairs[alias] = pair
            onChange()
            return pair
        }
    }

    private class KeyStoreFake : KeyStoreSpi() {
        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
        override fun engineLoad(param: KeyStore.LoadStoreParameter?) = Unit
        override fun engineContainsAlias(alias: String) = alias in pairs
        override fun engineGetKey(alias: String, password: CharArray?): Key? = pairs[alias]?.private
        override fun engineDeleteEntry(alias: String) {
            pairs.remove(alias)
            onChange()
        }
        override fun engineAliases(): Enumeration<String> = Collections.enumeration(pairs.keys.toList())
        override fun engineSize() = pairs.size
        override fun engineIsKeyEntry(alias: String) = alias in pairs
        override fun engineIsCertificateEntry(alias: String) = false
        override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null
        override fun engineGetCertificate(alias: String): Certificate? = null
        override fun engineGetCreationDate(alias: String): Date? = null
        override fun engineGetCertificateAlias(cert: Certificate): String? = null
        override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<out Certificate>?) = unused()
        override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<out Certificate>?) = unused()
        override fun engineSetCertificateEntry(alias: String, cert: Certificate) = unused()
        override fun engineStore(stream: OutputStream?, password: CharArray?) = unused()

        private fun unused(): Unit = error("The vault does not use this")
    }

    private const val KEY_BITS = 2048
}

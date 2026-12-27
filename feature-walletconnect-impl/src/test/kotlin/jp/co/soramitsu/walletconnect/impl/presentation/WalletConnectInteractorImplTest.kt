package jp.co.soramitsu.walletconnect.impl.presentation

import co.jp.soramitsu.walletconnect.domain.WalletConnectEvmReview
import co.jp.soramitsu.walletconnect.model.WalletConnectRequest
import co.jp.soramitsu.walletconnect.model.WalletConnectValidation
import co.jp.soramitsu.walletconnect.model.WalletConnectVerifyContext
import io.mockk.MockKMatcherScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.common.data.network.config.FeatureToggleConfig
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.core.models.CryptoType
import jp.co.soramitsu.fearless_utils.encrypt.EncryptionType
import jp.co.soramitsu.fearless_utils.encrypt.Signer
import jp.co.soramitsu.fearless_utils.encrypt.keypair.BaseKeypair
import jp.co.soramitsu.fearless_utils.encrypt.keypair.Keypair
import jp.co.soramitsu.fearless_utils.encrypt.keypair.ethereum.EthereumKeypairFactory
import jp.co.soramitsu.fearless_utils.encrypt.keypair.substrate.SubstrateKeypairFactory
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.ss58.SS58Encoder
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainsRepository
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumChainConnection
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EthereumRemoteSource
import jp.co.soramitsu.walletconnect.impl.presentation.ParityRuntimes.cases
import jp.co.soramitsu.walletconnect.impl.presentation.ParityRuntimes.text
import jp.co.soramitsu.walletconnect.impl.presentation.summary.WalletConnectRequestDecoder
import jp.co.soramitsu.walletconnect.impl.presentation.summary.WalletConnectRequestSummary
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.web3j.crypto.Credentials
import org.web3j.crypto.Keys
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.Sign
import org.web3j.crypto.StructuredDataEncoder
import org.web3j.crypto.TransactionDecoder
import org.web3j.crypto.transaction.type.Transaction1559
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.methods.response.EthEstimateGas
import org.web3j.protocol.core.methods.response.EthGasPrice
import org.web3j.protocol.core.methods.response.EthGetTransactionCount
import java.math.BigInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class WalletConnectInteractorImplTest {

    private val evmAddress = "0x8ba1f109551bd432803012645ac136ddd64dba72"

    private val chainsRepository = mockk<ChainsRepository>()
    private val ethereumSource = mockk<EthereumRemoteSource>()
    private val accountRepository = mockk<AccountRepository>()
    private val keypairProvider = mockk<KeypairProvider>()
    private val sessionClient = FakeSessionClient()
    private val transactionSender = FakeTransactionSender()
    private val signedRequests = WalletConnectSignedRequests()
    private val featureToggles = featureToggleStore()

    @Test
    fun `malformed personal message fails the request without reading keys`() {
        sessionClient.activeSession = session("eip155:1:$evmAddress")
        val request = sessionRequest(id = 11, method = "personal_sign", params = """["0xzz", "$evmAddress"]""", chainId = "eip155:1")

        val outcome = sign(ethereumChain, request)

        assertTrue(outcome.signError is WalletConnectRequestRejectedException)
        assertEquals(11L, (sessionClient.responses.single() as WalletConnectResponse.Error).id)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
    }

    @Test
    fun `params that are not json fail the request instead of throwing`() {
        val request = sessionRequest(id = 12, method = "polkadot_signMessage", params = "not json", chainId = polkadotChain.caip2id)

        val outcome = sign(polkadotChain, request)

        assertTrue(outcome.signError is WalletConnectRequestRejectedException)
        assertTrue(sessionClient.responses.single() is WalletConnectResponse.Error)
    }

    @Test
    fun `account the session did not approve is refused before any key is read`() {
        val approved = SubstrateKeypairFactory.generate(EncryptionType.ED25519, seed(1))
        val otherWallet = SubstrateKeypairFactory.generate(EncryptionType.ED25519, seed(2))
        sessionClient.activeSession = session("${polkadotChain.caip2id}:${SS58Encoder.encode(approved.publicKey, 0)}")
        val request = polkadotSignMessage(id = 21, address = SS58Encoder.encode(otherWallet.publicKey, 0))

        val outcome = sign(polkadotChain, request)

        assertTrue(outcome.signError is WalletConnectRequestRejectedException)
        assertTrue(sessionClient.responses.single() is WalletConnectResponse.Error)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
    }

    @Test
    fun `request is refused when the session is gone`() {
        val keypair = SubstrateKeypairFactory.generate(EncryptionType.ED25519, seed(1))
        val request = polkadotSignMessage(id = 22, address = SS58Encoder.encode(keypair.publicKey, 0))

        val outcome = sign(polkadotChain, request)

        assertTrue(outcome.signError is WalletConnectRequestRejectedException)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
    }

    @Test
    fun `request for another network than the screen's is refused`() {
        val keypair = SubstrateKeypairFactory.generate(EncryptionType.ED25519, seed(1))
        val address = SS58Encoder.encode(keypair.publicKey, 2)
        sessionClient.activeSession = session("polkadot:${KUSAMA_GENESIS.take(32)}:$address")
        val request = sessionRequest(
            id = 23,
            method = "polkadot_signMessage",
            params = """{"address": "$address", "message": "hello"}""",
            chainId = "polkadot:${KUSAMA_GENESIS.take(32)}"
        )

        val outcome = sign(polkadotChain, request)

        assertTrue(outcome.signError is WalletConnectRequestRejectedException)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
    }

    @Test
    fun `ethereum method on a polkadot network is refused`() {
        val keypair = SubstrateKeypairFactory.generate(EncryptionType.ED25519, seed(1))
        val address = SS58Encoder.encode(keypair.publicKey, 0)
        sessionClient.activeSession = session("${polkadotChain.caip2id}:$address")
        val request = sessionRequest(
            id = 24,
            method = "personal_sign",
            params = """["0x68656c6c6f", "$address"]""",
            chainId = polkadotChain.caip2id
        )

        val outcome = sign(polkadotChain, request)

        assertTrue(outcome.signError is WalletConnectRequestRejectedException)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
    }

    @Test
    fun `message is signed with the key of exactly the approved account in any SS58 format`() {
        val keypair = SubstrateKeypairFactory.generate(EncryptionType.ED25519, seed(1))
        sessionClient.activeSession = session("${polkadotChain.caip2id}:${SS58Encoder.encode(keypair.publicKey, 0)}")
        coEvery { keypairProvider.getKeypairFor(polkadotChain, sameBytes(keypair.publicKey)) } returns keypair
        coEvery { keypairProvider.getCryptoTypeFor(polkadotChain, sameBytes(keypair.publicKey)) } returns CryptoType.ED25519
        val request = polkadotSignMessage(id = 25, address = SS58Encoder.encode(keypair.publicKey, 42), message = "hello")

        val outcome = sign(polkadotChain, request)

        assertTrue(outcome.succeeded)
        val signature = Json.parseToJsonElement(singleResult()).jsonObject["signature"]?.jsonPrimitive?.content.orEmpty().fromHex()
        assertTrue(Signer.verifyEd25519("<Bytes>hello</Bytes>".encodeToByteArray(), signature, keypair.publicKey))
    }

    @Test
    fun `a failure that names a node, its key or a file is shown to the user and never sent to the dApp`() {
        val keypair = SubstrateKeypairFactory.generate(EncryptionType.ED25519, seed(1))
        val address = SS58Encoder.encode(keypair.publicKey, 0)
        sessionClient.activeSession = session("${polkadotChain.caip2id}:$address")
        val leak = "https://node.private.example/key/s3cr3t (10.1.2.3) /data/user/0/wallet.db"
        coEvery { keypairProvider.getKeypairFor(any(), any()) } throws IllegalStateException(leak)
        coEvery { keypairProvider.getCryptoTypeFor(any(), any()) } returns CryptoType.ED25519

        val outcome = sign(polkadotChain, polkadotSignMessage(id = 26, address = address))

        assertEquals(leak, outcome.signError?.message)
        // The request stays pending, for the user to try again or reject.
        assertTrue(sessionClient.responses.isEmpty())
    }

    @Test
    fun `typed data is signed with the approved account's key whatever the address case`() {
        val keypair = EthereumKeypairFactory.createWithPrivateKey(seed(3))
        val address = Credentials.create(keypair.privateKey.toHexString()).address
        sessionClient.activeSession = session("eip155:1:$address")
        coEvery { keypairProvider.getKeypairFor(ethereumChain, sameBytes(address.fromHex())) } answers { keypair.ownedCopy() }
        val request = typedData(id = 26, address = Keys.toChecksumAddress(address), chainId = "1")

        val outcome = sign(ethereumChain, request)

        assertTrue(outcome.succeeded)
        val result = singleResult().fromHex()
        val signatureData = Sign.SignatureData(result.copyOfRange(64, 65), result.copyOfRange(0, 32), result.copyOfRange(32, 64))
        val hash = StructuredDataEncoder(typedDataJson(chainId = "1")).hashStructuredData()
        assertEquals(Sign.publicKeyFromPrivate(BigInteger(1, keypair.privateKey)), Sign.signedMessageHashToKey(hash, signatureData))
    }

    @Test
    fun `polkadot transaction for another genesis hash is refused before any key is read`() {
        val keypair = SubstrateKeypairFactory.generate(EncryptionType.ED25519, seed(1))
        val address = SS58Encoder.encode(keypair.publicKey, 0)
        sessionClient.activeSession = session("${polkadotChain.caip2id}:$address")

        val outcome = sign(polkadotChain, polkadotTransaction(id = 31, address = address, genesisHash = "0x$KUSAMA_GENESIS"))

        assertTrue(outcome.signError is WalletConnectRequestRejectedException)
        assertTrue(sessionClient.responses.single() is WalletConnectResponse.Error)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
    }

    @Test
    fun `polkadot transaction naming another account in its payload is refused`() {
        val keypair = SubstrateKeypairFactory.generate(EncryptionType.ED25519, seed(1))
        val other = SubstrateKeypairFactory.generate(EncryptionType.ED25519, seed(2))
        val address = SS58Encoder.encode(keypair.publicKey, 0)
        sessionClient.activeSession = session("${polkadotChain.caip2id}:$address")
        val request = polkadotTransaction(id = 32, address = address, payloadAddress = SS58Encoder.encode(other.publicKey, 0))

        val outcome = sign(polkadotChain, request)

        assertTrue(outcome.signError is WalletConnectRequestRejectedException)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
    }

    @Test
    fun `polkadot js transaction is signed over the payload Polkadot verifies`() {
        // The parity vector's key and its mortal transfer on Polkadot 2005000, which lists CheckMetadataHash.
        val keypair = BaseKeypair(ParityRuntimes.keypairPrivateKey, ParityRuntimes.keypairPublicKey)
        val address = SS58Encoder.encode(keypair.publicKey, 0)
        sessionClient.activeSession = session("${polkadotChain.caip2id}:$address")
        coEvery { keypairProvider.getKeypairFor(polkadotChain, sameBytes(keypair.publicKey)) } returns keypair
        coEvery { keypairProvider.getCryptoTypeFor(polkadotChain, sameBytes(keypair.publicKey)) } returns CryptoType.ED25519
        val runtime = ParityRuntimes.runtime("polkadot")
        val chain = ParityRuntimes.chain("polkadot")
        val case = chain.cases()[1]
        val payload = ParityRuntimes.signerPayload(chain, case, ParityRuntimes.callOf(runtime, case), SS58Encoder.encode(keypair.publicKey, 42))
        val request = sessionRequest(
            id = 33,
            method = "polkadot_signTransaction",
            params = buildJsonObject {
                put("address", address)
                put("transactionPayload", payload)
            }.toString(),
            chainId = polkadotChain.caip2id
        )

        val outcome = sign(polkadotChain, request, interactor(runtimeSource = { runtime }))

        assertTrue(outcome.succeeded)
        val result = Json.parseToJsonElement(singleResult()).jsonObject
        val signature = result["signature"]?.jsonPrimitive?.content.orEmpty().fromHex()
        assertEquals("33", result["id"]?.jsonPrimitive?.content)
        // A MultiSignature: the Ed25519 type byte, then the signature polkadot.js verifies.
        assertEquals(0.toByte(), signature[0])
        assertTrue(Signer.verifyEd25519(case.text("signingPayload").fromHex(), signature.copyOfRange(1, signature.size), keypair.publicKey))
        // Ed25519 is deterministic: the same signature the parity extrinsic carries.
        assertTrue(case.text("extrinsic").contains(signature.copyOfRange(1, signature.size).toHexString(withPrefix = false)))
    }

    @Test
    fun `polkadot transaction waits for the network runtime instead of signing without it`() {
        val keypair = SubstrateKeypairFactory.generate(EncryptionType.ED25519, seed(1))
        val address = SS58Encoder.encode(keypair.publicKey, 0)
        sessionClient.activeSession = session("${polkadotChain.caip2id}:$address")

        val outcome = sign(polkadotChain, polkadotTransaction(id = 37, address = address), interactor(runtimeSource = { null }))

        assertTrue(outcome.signError is PolkadotRuntimeUnavailableException)
        // Not refused: the request stays pending, so the user can sign once the runtime is loaded.
        assertTrue(sessionClient.responses.isEmpty())
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
    }

    @Test
    fun `immortal polkadot transaction is refused before any key is read`() {
        val keypair = SubstrateKeypairFactory.generate(EncryptionType.ED25519, seed(1))
        val address = SS58Encoder.encode(keypair.publicKey, 0)
        sessionClient.activeSession = session("${polkadotChain.caip2id}:$address")

        val outcome = sign(polkadotChain, polkadotTransaction(id = 38, address = address, era = "0x00"))

        assertEquals(PolkadotRefusal.NeverExpires, (outcome.signError as PolkadotTransactionRefusedException).refusal)
        assertTrue(sessionClient.responses.single() is WalletConnectResponse.Error)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
    }

    @Test
    fun `transaction signing on an Ethereum based network is refused`() {
        val keypair = EthereumKeypairFactory.createWithPrivateKey(seed(3))
        val address = Credentials.create(keypair.privateKey.toHexString()).address
        sessionClient.activeSession = session("${moonbeamChain.caip2id}:$address")
        val request = polkadotTransaction(id = 34, address = address, genesisHash = "0x$MOONBEAM_GENESIS", chainId = moonbeamChain.caip2id)

        val outcome = sign(moonbeamChain, request)

        assertTrue(outcome.signError is WalletConnectRequestRejectedException)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
    }

    @Test
    fun `typed data whose domain names another chain is refused before any key is read`() {
        val keypair = EthereumKeypairFactory.createWithPrivateKey(seed(3))
        val address = Credentials.create(keypair.privateKey.toHexString()).address
        sessionClient.activeSession = session("eip155:1:$address")

        val outcome = sign(ethereumChain, typedData(id = 35, address = address, chainId = "137"))

        assertTrue(outcome.signError is WalletConnectRequestRejectedException)
        assertTrue(sessionClient.responses.single() is WalletConnectResponse.Error)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
    }

    @Test
    fun `an EVM key read for a transaction reaches the signer as bytes and is wiped after signing`() {
        val keysRead = mutableListOf<Keypair>()
        val address = approveEvmAccount(keysRead)
        val keyAtSigning = mutableListOf<ByteArray>()
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } answers {
            keyAtSigning += thirdArg<ByteArray>().copyOf()
            Result.success("0xsigned")
        }

        assertTrue(signReviewedTransaction(ethTransaction(id = 90, from = address)).succeeded)

        assertArrayEquals(EthereumKeypairFactory.createWithPrivateKey(seed(3)).privateKey, keyAtSigning.single())
        assertTrue(keysRead.single().privateKey.all { it == 0.toByte() })
    }

    @Test
    fun `an EVM key read for typed data or a personal message is wiped after signing`() {
        val keysRead = mutableListOf<Keypair>()
        val address = approveEvmAccount(keysRead)
        val personal = sessionRequest(
            id = 92,
            method = "personal_sign",
            params = """["0x68656c6c6f", "$address"]""",
            chainId = "eip155:1"
        )

        assertTrue(sign(ethereumChain, typedData(id = 91, address = address, chainId = "1")).succeeded)
        assertTrue(sign(ethereumChain, personal).succeeded)

        assertEquals(2, keysRead.size)
        assertTrue(keysRead.all { keypair -> keypair.privateKey.all { it == 0.toByte() } })
    }

    @Test
    fun `a key that belongs to another account is wiped and signs nothing`() {
        val keysRead = mutableListOf<Keypair>()
        val address = approveEvmAccount()
        val other = EthereumKeypairFactory.createWithPrivateKey(seed(9))
        coEvery { keypairProvider.getKeypairFor(ethereumChain, any()) } answers { other.ownedCopy().also { keysRead += it } }

        val outcome = sign(ethereumChain, typedData(id = 93, address = address, chainId = "1"))

        assertFalse(outcome.succeeded)
        assertTrue(keysRead.single().privateKey.all { it == 0.toByte() })
    }

    @Test
    fun `typed data domain chain id is compared whether written as a number, decimal or hex`() {
        val keypair = EthereumKeypairFactory.createWithPrivateKey(seed(3))
        val address = Credentials.create(keypair.privateKey.toHexString()).address
        sessionClient.activeSession = session("eip155:1:$address")
        coEvery { keypairProvider.getKeypairFor(ethereumChain, any()) } answers { keypair.ownedCopy() }

        assertTrue(sign(ethereumChain, typedData(id = 36, address = address, chainId = "\"1\"")).succeeded)
        assertTrue(sign(ethereumChain, typedData(id = 37, address = address, chainId = "\"0x89\"")).signError is WalletConnectRequestRejectedException)
    }

    @Test
    fun `ethereum transaction for another chain is refused before any key is read`() {
        val keypair = EthereumKeypairFactory.createWithPrivateKey(seed(3))
        val address = Credentials.create(keypair.privateKey.toHexString()).address
        sessionClient.activeSession = session("eip155:1:$address")

        val outcome = sign(ethereumChain, ethTransaction(id = 38, from = address, extra = """"chainId": "0x38","""))

        assertTrue(outcome.signError is WalletConnectRequestRejectedException)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
    }

    @Test
    fun `ethereum transaction without a sender is refused`() {
        val keypair = EthereumKeypairFactory.createWithPrivateKey(seed(3))
        val address = Credentials.create(keypair.privateKey.toHexString()).address
        sessionClient.activeSession = session("eip155:1:$address")
        val request = sessionRequest(
            id = 39,
            method = "eth_signTransaction",
            params = """[{"to": "0x1111111111111111111111111111111111111111", "value": "0x1"}]""",
            chainId = "eip155:1"
        )

        val outcome = sign(ethereumChain, request)

        assertTrue(outcome.signError is WalletConnectRequestRejectedException)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
    }

    @Test
    fun `a bridge call without an inline chain id gets the approved network and the supplied fee limits`() {
        val address = approveEvmAccount()
        val raw = slot<RawTransaction>()
        coEvery { ethereumSource.signRawTransaction("1", capture(raw), any()) } returns Result.success("0xsigned")
        val request = ethTransaction(
            id = 40, from = address,
            extra = """"nonce":"0x3", "gas":"0x30d40", "maxFeePerGas":"0x20", "maxPriorityFeePerGas":"0x3", "input":"0x12345678","""
        )

        assertTrue(signReviewedTransaction(request).succeeded)

        val tx = raw.captured.transaction as Transaction1559
        assertEquals(1L, tx.chainId)
        assertEquals(BigInteger.valueOf(32), tx.maxFeePerGas)
        assertEquals(BigInteger.valueOf(3), tx.maxPriorityFeePerGas)
        assertEquals(BigInteger.valueOf(200_000), tx.gasLimit)
        assertEquals("12345678", tx.data)
        assertEquals(listOf("0xsigned"), transactionSender.sent)
    }

    @Test
    fun `legacy and type two calls sign exactly the gas and fee fields presented for review`() {
        val address = approveEvmAccount()
        val node = mockk<EthereumChainConnection> {
            coEvery { awaitWeb3j() } returns mockk()
            every { service } returns mockk()
        }
        val pool = mockk<EthereumConnectionPool> { coEvery { await("1") } returns node }
        val signer = interactor(signingSource = EthereumRemoteSource(pool))
        val decoder = WalletConnectRequestDecoder { null }

        for ((index, fields) in listOf(
            """"gasPrice":"0x1"""",
            """"type":"0x2","maxFeePerGas":"0x773594000","maxPriorityFeePerGas":"0x77359400""""
        ).withIndex()) {
            val request = ethTransaction(
                id = 100L + index, from = address,
                extra = """$fields,"nonce":"0x2","gas":"0x7530","input":"0xdeadbeef","""
            )
            val review = runBlocking { decoder.summary(ethereumChain, request) } as WalletConnectRequestSummary.EvmTransaction

            assertTrue(signReviewedTransaction(request, signer).succeeded)

            // Only the local fake sender receives these synthetic bytes.
            val signed = TransactionDecoder.decode(transactionSender.sent[index])
            assertEquals(review.to.lowercase(), signed.to)
            assertEquals(review.value, signed.value)
            assertEquals(review.selector, "0x" + signed.data)
            assertEquals(review.gasLimit, signed.gasLimit)
            assertEquals(BigInteger.valueOf(2), signed.nonce)
            assertEquals(BigInteger.valueOf(30_000), signed.gasLimit)
            assertEquals("deadbeef", signed.data)
            if (index == 0) {
                assertEquals(review.gasPrice, signed.gasPrice)
            } else {
                val typed = signed.transaction as Transaction1559
                assertEquals(1L, typed.chainId)
                assertEquals(review.maxFeePerGas, typed.maxFeePerGas)
                assertEquals(review.maxPriorityFeePerGas, typed.maxPriorityFeePerGas)
            }
        }
    }

    @Test
    fun `sign only keeps the reviewed gas price even if the node price changes`() {
        val address = approveEvmAccount()
        val web3 = mockk<Web3j>()
        val node = mockk<EthereumChainConnection> {
            coEvery { awaitWeb3j() } returns web3
            every { service } returns mockk()
        }
        val pool = mockk<EthereumConnectionPool> { coEvery { await("1") } returns node }
        every { web3.ethGetBlockByNumber(any(), any()) } throws IllegalStateException("legacy only")
        var price = "0x2a"
        every { web3.ethGasPrice() } returns mockk {
            every { send() } answers { EthGasPrice().apply { result = price } }
        }
        val signer = interactor(signingSource = EthereumRemoteSource(pool))
        val send = ethTransaction(145, address, """"nonce":"0x2","gas":"0x7530","input":"0xdeadbeef",""")
        val request = send.copy(request = send.request.copy(method = "eth_signTransaction"))

        val review = runBlocking { signer.prepareEvmTransaction(ethereumChain, request) }
        assertEquals(BigInteger.valueOf(42), review.gasPrice)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
        price = "0x99"
        assertTrue(sign(ethereumChain, request, signer, review).succeeded)
        val signed = TransactionDecoder.decode(singleResult())
        assertEquals(review.gasPrice, signed.gasPrice)
        assertEquals(review.gasLimit, signed.gasLimit)
        assertEquals(BigInteger.valueOf(2), signed.nonce)
        assertTrue(transactionSender.sent.isEmpty())
        coVerify(exactly = 1) { pool.await("1") }
        verify(exactly = 1) { web3.ethGasPrice() }
        verify(exactly = 0) { web3.ethGetTransactionCount(any(), any()) }
    }

    @Test
    fun `parallel previews only fetch an omitted nonce in signing order`() {
        val address = approveEvmAccount()
        val web3 = mockk<Web3j>()
        val node = mockk<EthereumChainConnection> {
            coEvery { awaitWeb3j() } returns web3
            every { service } returns mockk()
        }
        val pool = mockk<EthereumConnectionPool> { coEvery { await("1") } returns node }
        every { web3.ethGetTransactionCount(address, any()) } returns mockk {
            every { send() } answers {
                EthGetTransactionCount().apply { result = if (transactionSender.sent.isEmpty()) "0x7" else "0x8" }
            }
        }
        val signer = interactor(signingSource = EthereumRemoteSource(pool))
        val requests = listOf(152L, 153L).map { ethTransaction(it, address, """"gas":"0x7530","gasPrice":"0x1",""") }
        val previews = runBlocking { requests.map { signer.prepareEvmTransaction(ethereumChain, it) } }
        coVerify(exactly = 0) { pool.await(any()) }

        requests.zip(previews).forEach { (request, review) ->
            assertTrue(sign(ethereumChain, request, signer, review).succeeded)
        }
        assertEquals(listOf(7L, 8L), transactionSender.sent.map { TransactionDecoder.decode(it).nonce.toLong() })
        verify(exactly = 2) { web3.ethGetTransactionCount(address, any()) }
        verify(exactly = 0) { web3.ethEstimateGas(any()) }
        verify(exactly = 0) { web3.ethGasPrice() }
    }

    @Test
    fun `gas and nonce are resolved before the key is read and reused after a failed response`() {
        val address = approveEvmAccount()
        val web3 = mockk<Web3j>()
        val node = mockk<EthereumChainConnection> {
            coEvery { awaitWeb3j() } returns web3
            every { service } returns mockk()
        }
        val pool = mockk<EthereumConnectionPool> { coEvery { await("1") } returns node }
        every { web3.ethGetTransactionCount(address, any()) } returns mockk {
            every { send() } returns EthGetTransactionCount().apply { result = "0x7" }
        }
        every { web3.ethEstimateGas(any()) } returns mockk {
            every { send() } returns EthEstimateGas().apply { result = "0x30d40" }
        }
        val signer = interactor(signingSource = EthereumRemoteSource(pool))
        val request = ethTransaction(146, address, """"input":"0x1234","maxFeePerGas":"0x20","maxPriorityFeePerGas":"0x2",""")
        val review = runBlocking { signer.prepareEvmTransaction(ethereumChain, request) }
        assertEquals(BigInteger.valueOf(200_000), review.gasLimit)
        verify(exactly = 0) { web3.ethGetTransactionCount(any(), any()) }
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
        sessionClient.failNextResponses = 1
        assertTrue(sign(ethereumChain, request, signer, review).requestError != null)
        val reopened = runBlocking { signer.prepareEvmTransaction(ethereumChain, request) }
        assertTrue(reopened === review)
        assertTrue(sign(ethereumChain, request, signer, reopened).succeeded)
        val signed = TransactionDecoder.decode(transactionSender.sent.single()).transaction as Transaction1559
        assertEquals(BigInteger.valueOf(7), signed.nonce)
        assertEquals(review.gasLimit, signed.gasLimit)
        assertEquals(review.maxFeePerGas, signed.maxFeePerGas)
        assertEquals(review.maxPriorityFeePerGas, signed.maxPriorityFeePerGas)
        coVerify(exactly = 2) { pool.await("1") }
        verify(exactly = 1) { web3.ethEstimateGas(any()) }
        verify(exactly = 1) { web3.ethGetTransactionCount(address, any()) }
    }

    @Test
    fun `expired automatic fee cannot reach the signing key and a fixed price has no timer`() {
        val address = approveEvmAccount()
        val request = ethTransaction(161, address, """"nonce":"0x5","gas":"0x7530",""")
        val signer = interactor()
        val raw = RawTransaction.createTransaction(BigInteger.valueOf(5), BigInteger.ONE, BigInteger.valueOf(30_000), evmAddress, BigInteger.ONE, "")
        val clock = TestTimeSource()
        val review = PreparedEvmTransaction(request, raw, estimated = true, clock = clock)
        assertEquals(60_000L, review.remainingFeeMillis)
        clock += 60.seconds
        assertEquals(0L, review.remainingFeeMillis)
        assertTrue(sign(ethereumChain, request, signer, review).signError is EvmFeeExpired)
        assertTrue(sessionClient.responses.isEmpty())
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
        val fixed = runBlocking { signer.prepareEvmTransaction(ethereumChain, ethTransaction(162, address)) }
        assertEquals(null, fixed.remainingFeeMillis)
    }

    @Test
    fun `review that expires while fetching the pending nonce is refused before key access`() {
        val address = approveEvmAccount()
        val request = ethTransaction(163, address, """"input":"0xdeadbeef",""")
        val clock = TestTimeSource()
        val raw = RawTransaction.createTransaction(null, BigInteger.ONE, BigInteger.valueOf(30_000), evmAddress, BigInteger.ONE, "deadbeef")
        val review = PreparedEvmTransaction(request, raw, estimated = true, clock = clock)
        coEvery { ethereumSource.prepareRawTransaction("1", raw, address) } answers {
            clock += 61.seconds
            Result.success(raw)
        }
        assertTrue(sign(ethereumChain, request, interactor(), review).signError is EvmFeeExpired)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
        assertTrue(sessionClient.responses.isEmpty())
    }

    @Test
    fun `unknown status on reopening checks the original signed request and never re-estimates or re-signs`() {
        val address = approveEvmAccount()
        val request = ethTransaction(164, address, """"input":"0xdeadbeef",""")
        val raw = RawTransaction.createTransaction(BigInteger.ONE, BigInteger.ONE, BigInteger.valueOf(30_000), evmAddress, BigInteger.ONE, "deadbeef")
        coEvery { ethereumSource.prepareRawTransaction("1", any(), address, false) } returns Result.success(raw)
        coEvery { ethereumSource.signRawTransaction("1", raw, any()) } returns Result.success("0xdeadbeef")
        val recovery = mockk<EvmTransactionSender>()
        coEvery { recovery.send(any(), any()) } coAnswers {
            val signed = firstArg<SignedRequest.Transaction>()
            if (!signed.needsLookup) {
                signed.needsLookup = true
                throw EvmBroadcastUnknown("0xhash")
            }
            "0xhash"
        }
        val signer = interactor(sender = recovery)
        val review = runBlocking { signer.prepareEvmTransaction(ethereumChain, request) }
        assertTrue(requireNotNull(review.remainingFeeMillis) > 0L)
        assertTrue(sign(ethereumChain, request, signer, review).signError is EvmBroadcastUnknown)
        assertTrue(sessionClient.responses.isEmpty())
        val reopened = interactor(sender = recovery)
        val restored = runBlocking { reopened.prepareEvmTransaction(ethereumChain, request) }
        assertTrue(restored === review && restored.needsTransactionLookup)
        assertEquals(null, restored.remainingFeeMillis)
        assertTrue(sign(ethereumChain, request, reopened, restored).succeeded)
        assertEquals("0xhash", singleResult())
        assertTrue(!restored.needsTransactionLookup)
        coVerify(exactly = 1) { ethereumSource.prepareRawTransaction(any(), any(), any(), any()) }
        coVerify(exactly = 1) { ethereumSource.signRawTransaction(any(), any(), any()) }
        coVerify(exactly = 1) { keypairProvider.getKeypairFor(any(), any()) }
    }

    @Test
    fun `a changed transaction or missing approval never reads a key`() {
        val address = approveEvmAccount()
        val signer = interactor()
        val request = ethTransaction(147, address)
        val review = runBlocking { signer.prepareEvmTransaction(ethereumChain, request) }
        val other = ethTransaction(147, address, """"input":"0xaaaa",""")
        assertTrue(sign(ethereumChain, other, signer, review).signError is WalletConnectRequestRejectedException)
        assertTrue(sign(ethereumChain, request, signer).signError is WalletConnectRequestRejectedException)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
        assertTrue(transactionSender.sent.isEmpty())
    }

    @Test
    fun `fee preparation refuses an account the session has not approved before any RPC`() {
        val address = approveEvmAccount()
        val request = ethTransaction(148, address)
        sessionClient.activeSession = null
        val failure = runBlocking { runCatching { interactor().prepareEvmTransaction(ethereumChain, request) } }
        assertTrue(failure.exceptionOrNull() is WalletConnectRequestRejectedException)
        coVerify(exactly = 0) { ethereumSource.prepareRawTransaction(any(), any(), any(), any()) }
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
    }

    @Test
    fun `a request with conflicting gas limits is refused before any key is read`() {
        val address = approveEvmAccount()
        val request = ethTransaction(id = 44, from = address, extra = """"gas":"0x1", "gasLimit":"0x2",""")

        assertTrue(sign(ethereumChain, request).signError is WalletConnectRequestRejectedException)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
        assertTrue(transactionSender.sent.isEmpty())
    }

    @Test
    fun `send transaction retried after a failed response sends the same hash and never signs again`() {
        val address = approveEvmAccount()
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } returns Result.success("0xsigned")
        sessionClient.failNextResponses = 1
        val request = ethTransaction(id = 41, from = address)

        val first = signReviewedTransaction(request)
        val retry = signReviewedTransaction(request)

        assertTrue(first.requestError != null)
        assertTrue(retry.succeeded)
        assertEquals("0xhash1", retry.operationHash)
        assertEquals(listOf("0xhash1", "0xhash1"), results())
        assertEquals(listOf("0xsigned"), transactionSender.sent)
        coVerify(exactly = 1) { ethereumSource.signRawTransaction(any(), any(), any()) }
    }

    @Test
    fun `connection failure before submission keeps the same signed bytes for retry`() {
        val address = approveEvmAccount()
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } returns Result.success("0xsigned")
        transactionSender.failNextSends = 1
        val request = ethTransaction(id = 42, from = address)

        val first = signReviewedTransaction(request)
        val retry = signReviewedTransaction(request)

        assertTrue(first.signError != null)
        assertTrue(retry.succeeded)
        assertEquals(listOf("0xsigned", "0xsigned"), transactionSender.sent)
        coVerify(exactly = 1) { ethereumSource.signRawTransaction(any(), any(), any()) }
    }

    @Test
    fun `retry from a new screen reuses what an earlier screen signed`() {
        val address = approveEvmAccount()
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } returns Result.success("0xsigned")
        sessionClient.failNextResponses = 1
        val request = ethTransaction(id = 43, from = address)

        signReviewedTransaction(request, interactor())
        val retry = signReviewedTransaction(request, interactor())

        assertTrue(retry.succeeded)
        assertEquals(listOf("0xsigned"), transactionSender.sent)
        coVerify(exactly = 1) { ethereumSource.signRawTransaction(any(), any(), any()) }
    }

    @Test
    fun `request that Verify reports as a scam is refused before any key is read`() {
        val address = approveEvmAccount()
        val request = typedData(id = 51, address = address, chainId = "1")
        sessionClient.verifyContexts[51] = WalletConnectVerifyContext(
            validation = WalletConnectValidation.INVALID,
            verifiedOrigin = "https://drainer.example",
            claimedUrl = null,
            isScam = true
        )

        val outcome = sign(ethereumChain, request)

        assertTrue(outcome.signError is WalletConnectRequestRejectedException)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
    }

    @Test
    fun `a restored request cannot use a key on a blocked session`() {
        val address = approveEvmAccount()
        val active = requireNotNull(sessionClient.activeSession)
        val request = typedData(id = 61, address = address, chainId = "1")
        sessionClient.activeSession = active.copy(requiresReconnect = true)
        assertTrue(sign(ethereumChain, request).signError is WalletConnectRequestRejectedException)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }
        assertTrue(sessionClient.responses.single() is WalletConnectResponse.Error)
    }

    @Test
    fun `paused polkadot signing refuses the request before any key is read and leaves EVM requests alone`() {
        featureToggles.rememberRemoteVetoes(FeatureToggleConfig(polkadotDappSigningEnabled = false))
        val keypair = SubstrateKeypairFactory.generate(EncryptionType.ED25519, seed(1))
        val polkadotAddress = SS58Encoder.encode(keypair.publicKey, 0)
        sessionClient.activeSession = session("${polkadotChain.caip2id}:$polkadotAddress")

        val paused = sign(polkadotChain, polkadotSignMessage(id = 61, address = polkadotAddress))

        assertTrue(paused.signError is DappSigningPausedException)
        assertEquals(61L, (sessionClient.responses.single() as WalletConnectResponse.Error).id)
        coVerify(exactly = 0) { keypairProvider.getKeypairFor(any(), any()) }

        sessionClient.responses.clear()
        val approvedEvmAddress = approveEvmAccount()
        assertTrue(sign(ethereumChain, typedData(id = 62, address = approvedEvmAddress, chainId = "1")).succeeded)
    }

    @Test
    fun `paused EVM signing never broadcasts a transaction signed before the pause`() {
        val address = approveEvmAccount()
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } returns Result.success("0xsigned")
        transactionSender.failNextSends = 1
        val request = ethTransaction(id = 63, from = address)

        val first = signReviewedTransaction(request)
        featureToggles.rememberRemoteVetoes(FeatureToggleConfig(evmDappSigningEnabled = false))
        val retry = sign(ethereumChain, request)

        assertTrue(first.signError != null)
        assertTrue(retry.signError is DappSigningPausedException)
        assertEquals(listOf("0xsigned"), transactionSender.sent)
        assertEquals(63L, (sessionClient.responses.single() as WalletConnectResponse.Error).id)
    }

    @Test
    fun `a pause that arrives while the key is read returns no signature`() {
        val keypair = SubstrateKeypairFactory.generate(EncryptionType.ED25519, seed(1))
        val address = SS58Encoder.encode(keypair.publicKey, 0)
        sessionClient.activeSession = session("${polkadotChain.caip2id}:$address")
        coEvery { keypairProvider.getCryptoTypeFor(polkadotChain, sameBytes(keypair.publicKey)) } returns CryptoType.ED25519
        coEvery { keypairProvider.getKeypairFor(polkadotChain, sameBytes(keypair.publicKey)) } answers {
            featureToggles.rememberRemoteVetoes(FeatureToggleConfig(polkadotDappSigningEnabled = false))
            keypair
        }

        val outcome = sign(polkadotChain, polkadotSignMessage(id = 67, address = address))

        assertTrue(outcome.signError is DappSigningPausedException)
        assertEquals(67L, (sessionClient.responses.single() as WalletConnectResponse.Error).id)
    }

    @Test
    fun `a pause that arrives after an EVM transaction is signed stops its broadcast`() {
        val address = approveEvmAccount()
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } answers {
            featureToggles.rememberRemoteVetoes(FeatureToggleConfig(evmDappSigningEnabled = false))
            Result.success("0xsigned")
        }

        val outcome = signReviewedTransaction(ethTransaction(id = 68, from = address))

        assertTrue(outcome.signError is DappSigningPausedException)
        assertEquals(emptyList<String>(), transactionSender.sent)
        assertEquals(68L, (sessionClient.responses.single() as WalletConnectResponse.Error).id)
    }

    @Test
    fun `a pause that arrives while the node is being reached stops the broadcast`() {
        val address = approveEvmAccount()
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } returns Result.success("0xsigned")
        transactionSender.whileConnecting = {
            featureToggles.rememberRemoteVetoes(FeatureToggleConfig(evmDappSigningEnabled = false))
        }

        val outcome = signReviewedTransaction(ethTransaction(id = 69, from = address))

        assertTrue(outcome.signError is DappSigningPausedException)
        assertEquals(emptyList<String>(), transactionSender.sent)
        assertEquals(69L, (sessionClient.responses.single() as WalletConnectResponse.Error).id)
    }

    @Test
    fun `a pause holds through fetches without the key until an explicit true lifts it`() {
        val keypair = SubstrateKeypairFactory.generate(EncryptionType.ED25519, seed(1))
        val address = SS58Encoder.encode(keypair.publicKey, 0)
        sessionClient.activeSession = session("${polkadotChain.caip2id}:$address")
        coEvery { keypairProvider.getKeypairFor(polkadotChain, sameBytes(keypair.publicKey)) } returns keypair
        coEvery { keypairProvider.getCryptoTypeFor(polkadotChain, sameBytes(keypair.publicKey)) } returns CryptoType.ED25519

        featureToggles.rememberRemoteVetoes(FeatureToggleConfig(polkadotDappSigningEnabled = false))
        assertTrue(sign(polkadotChain, polkadotSignMessage(id = 64, address = address)).signError is DappSigningPausedException)
        featureToggles.rememberRemoteVetoes(FeatureToggleConfig())
        assertTrue(sign(polkadotChain, polkadotSignMessage(id = 65, address = address)).signError is DappSigningPausedException)

        featureToggles.rememberRemoteVetoes(FeatureToggleConfig(polkadotDappSigningEnabled = true))
        assertTrue(sign(polkadotChain, polkadotSignMessage(id = 66, address = address)).succeeded)
    }

    private class Outcome {
        var signError: Exception? = null
        var operationHash: String? = null
        var succeeded = false
        var requestError: Throwable? = null
    }

    @Test
    fun `restarting after lost reply cannot sign or submit the same payment under a new id`() {
        val address = approveEvmAccount()
        val web3 = mockk<Web3j>()
        val connection = mockk<EthereumChainConnection> {
            coEvery { awaitWeb3j() } returns web3
            every { service } returns mockk()
        }
        val pool = mockk<EthereumConnectionPool> { coEvery { await("1") } returns connection }
        every { web3.ethSendRawTransaction(any()) } returns mockk {
            every { send() } throws java.io.IOException("lost reply")
        }
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } returns Result.success("0xdeadbeef")
        val storage = broadcastStorage()
        fun restarted() = interactor(
            sender = PoolEvmTransactionSender(pool),
            ledger = WalletConnectSignedRequests(),
            journal = WalletConnectBroadcastJournal(storage, pool)
        )
        val first = signReviewedTransaction(ethTransaction(200L, address), restarted())
        assertTrue(first.signError is EvmBroadcastUnknown)
        val next = ethTransaction(201L, address, """"nonce":"0x5","gas":"0x6000","gasPrice":"0x3",""")
        coEvery { ethereumSource.prepareRawTransaction("1", any(), address, any()) } returns
            Result.failure(java.io.IOException("offline"))
        val recovery = restarted()
        val lookup = runBlocking { recovery.prepareEvmTransaction(ethereumChain, next) }
        assertTrue(lookup.needsTransactionLookup)
        val retry = sign(ethereumChain, next, recovery, lookup)
        assertTrue(retry.signError is EvmBroadcastUnknown)
        assertEquals((first.signError as EvmBroadcastUnknown).transactionHash, (retry.signError as EvmBroadcastUnknown).transactionHash)
        verify(exactly = 1) { web3.ethSendRawTransaction(any()) }
        coVerify(exactly = 1) { ethereumSource.signRawTransaction("1", any(), any()) }
        val changed = sessionRequest(200L, "personal_sign", """["0x68656c6c6f", "$address"]""", "eip155:1")
        assertTrue(sign(ethereumChain, changed, restarted()).signError is WalletConnectRequestRejectedException)
        coVerify(exactly = 1) { keypairProvider.getKeypairFor(any(), any()) }
    }

    // Defect 5: a dApp retry with new calldata (a later deadline) under a new id got past the per-payment record and
    // paid again. Written against the API of 05b432b9d; only retryTestInteractor differs between the two versions.
    @Test
    fun shouldNotBroadcastNewCalldata_whenAnEarlierDappSendIsUnknown() {
        val address = approveEvmAccount()
        val (web3, pool) = lostReplyNode()
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } returns Result.success("0xdeadbeef") andThen
            Result.success("0xcafefeed")
        val requests = broadcastStorage()
        val gates = broadcastStorage()
        fun restarted() = retryTestInteractor(
            chainsRepository, ethereumSource, accountRepository, keypairProvider, featureToggles, sessionClient, pool, requests, gates
        )
        val first = ethTransaction(600L, address, """"nonce":"0x4","gas":"0x5208","gasPrice":"0x2","data":"0xaa",""")
        assertTrue(signReviewedTransaction(first, restarted()).signError is EvmBroadcastUnknown)

        val retry = ethTransaction(601L, address, """"gas":"0x5208","gasPrice":"0x2","data":"0xbb",""")
        val outcome = signReviewedTransaction(retry, restarted())

        assertTrue(outcome.signError != null)
        verify(exactly = 1) { web3.ethSendRawTransaction(any()) }
    }

    @Test
    fun theSameCallIsSignedAgainWithTheRecordedNonceAndAnotherNonceIsRefused() {
        val address = approveEvmAccount()
        val (web3, pool) = lostReplyNode()
        val signedNonces = mutableListOf<BigInteger?>()
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } answers {
            signedNonces += secondArg<RawTransaction>().nonce
            Result.success(if (signedNonces.size == 1) "0xdeadbeef" else "0xcafefeed")
        }
        val gates = broadcastStorage()

        // A fresh request journal stands for one whose record is gone; the sender's gate record stays.
        fun restarted() = retryTestInteractor(
            chainsRepository, ethereumSource, accountRepository, keypairProvider, featureToggles, sessionClient, pool,
            broadcastStorage(), gates
        )
        assertTrue(signReviewedTransaction(ethTransaction(610L, address), restarted()).signError is EvmBroadcastUnknown)
        val otherNonce = signReviewedTransaction(ethTransaction(611L, address, """"nonce":"0x5","gas":"0x5208","gasPrice":"0x2","""), restarted())
        assertTrue(otherNonce.signError is EvmSendRefused)
        val same = signReviewedTransaction(ethTransaction(612L, address, """"gas":"0x5208","gasPrice":"0x2","""), restarted())
        assertTrue(same.signError is EvmBroadcastUnknown)
        assertEquals(listOf(BigInteger.valueOf(4), BigInteger.valueOf(4)), signedNonces)
        verify(exactly = 2) { web3.ethSendRawTransaction(any()) }
        assertTrue(sessionClient.responses.filterIsInstance<WalletConnectResponse.Error>().none { it.message.contains("0x") })
    }

    // The first call may have landed: a server of the endpoint has its nonce and none has its receipt yet.
    @Test
    fun aCallWhoseNonceWasUsedWithoutAReceiptStopsTheNextOneUntilThatWasShown() {
        val address = approveEvmAccount()
        val (web3, pool) = lostReplyNode()
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } returns Result.success("0xdeadbeef") andThen
            Result.success("0xcafefeed")
        val gates = broadcastStorage()
        fun restarted() = retryTestInteractor(
            chainsRepository, ethereumSource, accountRepository, keypairProvider, featureToggles, sessionClient, pool,
            broadcastStorage(), gates
        )
        assertTrue(signReviewedTransaction(ethTransaction(640L, address), restarted()).signError is EvmBroadcastUnknown)
        every { web3.ethGetTransactionCount(any(), any()) } returns mockk {
            every { send() } returns EthGetTransactionCount().apply { result = "0x5" }
        }
        val hash = org.web3j.crypto.Hash.sha3("0xdeadbeef")

        // The same call and one with new calldata are both stopped, until the user saw why.
        for ((id, data) in listOf(641L to "", 642L to """"data":"0xbb",""")) {
            val next = signReviewedTransaction(ethTransaction(id, address, """"gas":"0x5208","gasPrice":"0x2",$data"""), restarted())
            assertEquals(hash, (next.signError as EvmSendUnverified).hash)
        }
        verify(exactly = 1) { web3.ethSendRawTransaction(any()) }
        assertTrue(sessionClient.responses.filterIsInstance<WalletConnectResponse.Error>().none { it.message.contains("0x") })

        runBlocking { UserScreen.showsOutcome(hash) }
        val sent = signReviewedTransaction(ethTransaction(643L, address, """"nonce":"0x5","gas":"0x5208","gasPrice":"0x2","""), restarted())
        assertTrue(sent.signError is EvmBroadcastUnknown)
        verify(exactly = 1) { web3.ethSendRawTransaction("0xcafefeed") }
    }

    // The same as above, with the request records of the dApp kept over the restart as they are on a phone. They held the
    // same call for good: no receipt ever comes, and only a finalized cancellation released it.
    @Test
    fun aCallThatNothingCanTellAboutHoldsTheSameCallUntilThatWasShownOnce() {
        val address = approveEvmAccount()
        val (web3, pool) = lostReplyNode()
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } returns Result.success("0xdeadbeef") andThen
            Result.success("0xcafefeed")
        val requests = broadcastStorage()
        val gates = broadcastStorage()
        fun restarted() = retryTestInteractor(
            chainsRepository, ethereumSource, accountRepository, keypairProvider, featureToggles, sessionClient, pool, requests, gates
        )
        fun latest(nonce: String) = every { web3.ethGetTransactionCount(any(), any()) } returns mockk {
            every { send() } returns EthGetTransactionCount().apply { result = nonce }
        }
        fun signAgain(id: Long) = signReviewedTransaction(ethTransaction(id, address), restarted())
        latest("0x4")
        assertTrue(signAgain(650L).signError is EvmBroadcastUnknown)
        val hash = org.web3j.crypto.Hash.sha3("0xdeadbeef")

        // While its nonce is unused it can still land: the call stays held and nothing else is said.
        assertTrue(signAgain(651L).signError is EvmBroadcastUnknown)

        latest("0x5")
        repeat(2) {
            val again = signAgain(652L).signError as EvmSendUnverified
            assertEquals(hash, again.hash)
            assertFalse(again.ofThisRequest)
            UserScreen.restarts()
        }
        assertTrue((signAgain(650L).signError as EvmSendUnverified).ofThisRequest)
        verify(exactly = 1) { web3.ethSendRawTransaction(any()) }

        // One message ends the hold of the call and of the account.
        runBlocking { UserScreen.showsOutcome(hash) }
        val sent = signReviewedTransaction(ethTransaction(653L, address, """"nonce":"0x5","gas":"0x5208","gasPrice":"0x2","""), restarted())
        assertTrue(sent.signError is EvmBroadcastUnknown)
        verify(exactly = 1) { web3.ethSendRawTransaction("0xcafefeed") }
        // The request that may have landed is never signed again.
        assertEquals(hash, (signAgain(650L).signError as EvmSendUnverified).hash)
    }

    // The same call signed again with its recorded nonce keeps the dApp's fees, so it is the same bytes. A node's
    // definite refusal of them says nothing of the first broadcast, which may still be in another pool. Before the fix
    // the refusal dropped the record, and a different call was signed with the next nonce: both could land.
    @Test
    fun shouldKeepTheRecord_whenTheSameBytesSentAgainAreRefused() {
        val address = approveEvmAccount()
        val (web3, pool) = lostReplyNode()
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } returns Result.success("0xdeadbeef")
        val gates = mutableMapOf<String, String>()
        fun restarted() = retryTestInteractor(
            chainsRepository, ethereumSource, accountRepository, keypairProvider, featureToggles, sessionClient, pool,
            broadcastStorage(), broadcastStorage(gates)
        )
        assertTrue(signReviewedTransaction(ethTransaction(620L, address), restarted()).signError is EvmBroadcastUnknown)
        refuseBroadcasts(web3)

        val again = signReviewedTransaction(ethTransaction(621L, address, """"gas":"0x5208","gasPrice":"0x2","""), restarted())

        assertTrue(again.signError != null && !again.succeeded)
        verify(exactly = 2) { web3.ethSendRawTransaction("0xdeadbeef") }
        assertTrue(gates.values.any { org.web3j.crypto.Hash.sha3("0xdeadbeef") in it })
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } returns Result.success("0xcafefeed")
        val other = signReviewedTransaction(
            ethTransaction(622L, address, """"nonce":"0x5","gas":"0x5208","gasPrice":"0x2","data":"0xbb","""), restarted()
        )
        assertTrue(other.signError is EvmSendRefused)
        verify(exactly = 0) { web3.ethSendRawTransaction("0xcafefeed") }
    }

    // A copy with new fees is new bytes, which no node had: its refusal drops it, and only it.
    @Test
    fun shouldDropOnlyTheNewCopy_whenACopyWithNewFeesIsRefused() {
        val address = approveEvmAccount()
        val (web3, pool) = lostReplyNode()
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } returns Result.success("0xdeadbeef") andThen
            Result.success("0xcafefeed") andThen Result.success("0xfeedface")
        val gates = mutableMapOf<String, String>()
        fun restarted() = retryTestInteractor(
            chainsRepository, ethereumSource, accountRepository, keypairProvider, featureToggles, sessionClient, pool,
            broadcastStorage(), broadcastStorage(gates)
        )
        assertTrue(signReviewedTransaction(ethTransaction(630L, address), restarted()).signError is EvmBroadcastUnknown)
        refuseBroadcasts(web3)

        val newFees = signReviewedTransaction(ethTransaction(631L, address, """"gas":"0x5208","gasPrice":"0x3","""), restarted())

        assertTrue(newFees.signError != null && !newFees.succeeded)
        verify(exactly = 1) { web3.ethSendRawTransaction("0xcafefeed") }
        assertTrue(gates.values.any { org.web3j.crypto.Hash.sha3("0xdeadbeef") in it })
        assertTrue(gates.values.none { org.web3j.crypto.Hash.sha3("0xcafefeed") in it })
        val other = signReviewedTransaction(
            ethTransaction(632L, address, """"nonce":"0x5","gas":"0x5208","gasPrice":"0x2","data":"0xbb","""), restarted()
        )
        assertTrue(other.signError is EvmSendRefused)
        verify(exactly = 0) { web3.ethSendRawTransaction("0xfeedface") }
    }

    // From now on every node definitely refuses each broadcast.
    private fun refuseBroadcasts(web3: Web3j) {
        every { web3.ethSendRawTransaction(any()) } returns mockk {
            every { send() } returns org.web3j.protocol.core.methods.response.EthSendTransaction().apply {
                error = org.web3j.protocol.core.Response.Error(-32_000, "insufficient funds for gas * price + value")
            }
        }
    }

    // A node that pools every broadcast, never answers one, and knows no receipt; the sender's nonce stays at 4.
    private fun lostReplyNode(): Pair<Web3j, EthereumConnectionPool> {
        val web3 = mockk<Web3j>()
        val connection = mockk<EthereumChainConnection> {
            coEvery { awaitWeb3j() } returns web3
            every { service } returns mockk()
        }
        val pool = mockk<EthereumConnectionPool> { coEvery { await("1") } returns connection }
        every { web3.ethSendRawTransaction(any()) } returns mockk {
            every { send() } throws java.io.IOException("lost reply")
        }
        every { web3.ethChainId() } returns mockk {
            every { send() } returns org.web3j.protocol.core.methods.response.EthChainId().apply { result = "0x1" }
        }
        every { web3.ethGetTransactionByHash(any()) } returns mockk {
            every { send() } returns org.web3j.protocol.core.methods.response.EthTransaction()
        }
        every { web3.ethGetTransactionReceipt(any()) } returns mockk {
            every { send() } returns org.web3j.protocol.core.methods.response.EthGetTransactionReceipt()
        }
        every { web3.ethGetTransactionCount(any(), any()) } returns mockk {
            every { send() } returns EthGetTransactionCount().apply { result = "0x4" }
        }
        return web3 to pool
    }

    @Test fun aFinalizedCancellationAfterRestartRequiresANewRequestAndExplicitApproval() {
        val address = approveEvmAccount()
        val firstSigned = "0xdeadbeef"
        val secondSigned = "0xcafefeed"
        val hash = org.web3j.crypto.Hash.sha3(firstSigned)
        val web3 = mockk<Web3j>()
        val connection = mockk<EthereumChainConnection> {
            coEvery { awaitWeb3j() } returns web3
            every { service } returns mockk()
        }
        val pool = mockk<EthereumConnectionPool> { coEvery { await("1") } returns connection }
        val storage = broadcastStorage()
        fun restarted() = interactor(
            sender = PoolEvmTransactionSender(pool),
            ledger = WalletConnectSignedRequests(),
            journal = WalletConnectBroadcastJournal(storage, pool)
        )
        every { web3.ethSendRawTransaction(firstSigned) } returns mockk {
            every { send() } throws java.io.IOException("lost reply")
        }
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } returns Result.success(firstSigned) andThen
            Result.success(secondSigned)
        // The dApp omitted the nonce. The signed transaction resolved it at approval.
        val original = ethTransaction(401, address, """"gas":"0x5208","gasPrice":"0x2",""")
        coEvery { ethereumSource.prepareRawTransaction("1", any(), address, true) } returns Result.success(
            RawTransaction.createEtherTransaction(
                BigInteger.valueOf(4), BigInteger.TWO, BigInteger.valueOf(21_000),
                "0x1111111111111111111111111111111111111111", BigInteger.ONE
            )
        )
        assertTrue(signReviewedTransaction(original, restarted()).signError is EvmBroadcastUnknown)
        web3.cancellationFixture(address, hash)
        val next = ethTransaction(402, address, """"nonce":"0x5","gas":"0x6000","gasPrice":"0x3",""")
        sessionClient.failNextResponses = 1
        for (request in listOf(next, original, next)) {
            val restored = restarted()
            val lookup = runBlocking { restored.prepareEvmTransaction(ethereumChain, request) }
            assertTrue(lookup.needsTransactionLookup)
            assertTrue(sign(ethereumChain, request, restored, lookup).signError is ReplacedEvmSubmission)
        }
        assertTrue(sessionClient.responses.all { it is WalletConnectResponse.Error })
        assertEquals(3, sessionClient.responses.size)
        val fresh = ethTransaction(403, address, """"nonce":"0x5","gas":"0x6000","gasPrice":"0x3",""")
        val signer = restarted()
        val review = runBlocking { signer.prepareEvmTransaction(ethereumChain, fresh) }
        assertTrue(!review.needsTransactionLookup)
        coVerify(exactly = 1) { ethereumSource.signRawTransaction(any(), any(), any()) }
        verify(exactly = 1) { web3.ethSendRawTransaction(any()) }
        val secondHash = org.web3j.crypto.Hash.sha3(secondSigned)
        every { web3.ethSendRawTransaction(secondSigned) } returns mockk {
            every { send() } returns org.web3j.protocol.core.methods.response.EthSendTransaction().apply { result = secondHash }
        }
        assertEquals(secondHash, sign(ethereumChain, fresh, signer, review).operationHash)
        verify(exactly = 1) { web3.ethSendRawTransaction(secondSigned) }
    }

    @Test fun aCachedReplyCannotBeSentToARevokedSession() {
        val address = approveEvmAccount()
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } returns Result.success("0xsigned")
        val request = ethTransaction(302, address)
        val signer = interactor()
        val review = runBlocking { signer.prepareEvmTransaction(ethereumChain, request) }
        sessionClient.failNextResponses = 1
        assertTrue(sign(ethereumChain, request, signer, review).requestError != null)
        sessionClient.activeSession = null
        assertTrue(sign(ethereumChain, request, signer, review).signError is WalletConnectRequestRejectedException)
        assertEquals(1, sessionClient.responses.filterIsInstance<WalletConnectResponse.Result>().size)
        assertEquals(1, transactionSender.sent.size)
    }

    @Test fun aLostRelayReplyCanBeRecoveredAfterRestartWhenFeeEstimationIsUnavailable() {
        val address = approveEvmAccount()
        val signed = "0xdeadbeef"
        val hash = org.web3j.crypto.Hash.sha3(signed)
        val web3 = mockk<Web3j>()
        val connection = mockk<EthereumChainConnection> {
            coEvery { awaitWeb3j() } returns web3
            every { service } returns mockk()
        }
        val pool = mockk<EthereumConnectionPool> { coEvery { await("1") } returns connection }
        every { web3.ethSendRawTransaction(signed) } returns mockk {
            every { send() } returns org.web3j.protocol.core.methods.response.EthSendTransaction().apply { result = hash }
        }
        val raw = RawTransaction.createTransaction(
            BigInteger.ONE, BigInteger.TEN, BigInteger.valueOf(30_000),
            "0x1111111111111111111111111111111111111111", BigInteger.ONE, "deadbeef"
        )
        coEvery { ethereumSource.prepareRawTransaction("1", any(), address, false) } returns Result.success(raw)
        coEvery { ethereumSource.signRawTransaction("1", any(), any()) } returns Result.success(signed)
        val storage = broadcastStorage()
        fun restarted() = interactor(
            sender = PoolEvmTransactionSender(pool),
            ledger = WalletConnectSignedRequests(),
            journal = WalletConnectBroadcastJournal(storage, pool)
        )
        val request = ethTransaction(301, address, """"data":"0xdeadbeef",""")
        sessionClient.failNextResponses = 1
        assertTrue(signReviewedTransaction(request, restarted()).requestError != null)
        coEvery { ethereumSource.prepareRawTransaction("1", any(), address, any()) } returns
            Result.failure(java.io.IOException("already spent"))
        val retry = restarted()
        var closed = false
        retry.rejectSessionRequest(request.topic, request.request.id, onSuccess = { closed = true }, onError = { throw it })
        assertTrue(closed)
        assertEquals(listOf(hash), results())
        val restored = runBlocking { retry.prepareEvmTransaction(ethereumChain, request) } as PreparedEvmTransaction
        assertEquals(hash, restored.replyHash)
        assertEquals(null, restored.gasLimit)
        assertEquals(null, restored.remainingFeeMillis)
        val second = sign(ethereumChain, request, retry, restored)
        assertEquals(hash, second.operationHash)
        assertEquals(listOf(hash, hash), results())
        coVerify(exactly = 1) { ethereumSource.prepareRawTransaction(any(), any(), any(), any()) }
        coVerify(exactly = 1) { keypairProvider.getKeypairFor(any(), any()) }
        coVerify(exactly = 1) { ethereumSource.signRawTransaction("1", any(), any()) }
        verify(exactly = 1) { web3.ethSendRawTransaction(any()) }
    }

    private fun interactor(
        signingSource: EthereumRemoteSource = ethereumSource,
        sender: EvmTransactionSender = transactionSender,
        runtimeSource: PolkadotRuntimeSource = { null },
        journal: WalletConnectBroadcastJournal = WalletConnectBroadcastJournal(broadcastStorage(), mockk()),
        ledger: WalletConnectSignedRequests = signedRequests
    ) = WalletConnectInteractorImpl(
        chainsRepository = chainsRepository,
        ethereumSource = signingSource,
        accountRepository = accountRepository,
        keypairProvider = keypairProvider,
        runtimeSource = runtimeSource,
        broadcastJournal = journal,
        transactionSender = sender,
        featureToggles = featureToggles,
        sessionClient = sessionClient,
        signedRequests = ledger
    )

    private fun signReviewedTransaction(
        request: WalletConnectRequest,
        interactor: WalletConnectInteractorImpl = interactor()
    ): Outcome {
        val review = runBlocking { interactor.prepareEvmTransaction(ethereumChain, request) }
        return sign(ethereumChain, request, interactor, review)
    }

    private fun sign(
        chain: Chain,
        request: WalletConnectRequest,
        interactor: WalletConnectInteractorImpl = interactor(),
        review: WalletConnectEvmReview? = null
    ): Outcome = Outcome().also { outcome ->
        runBlocking {
            interactor.handleSignAction(
                chain = chain,
                topic = request.topic,
                recentSession = request,
                onSignError = { outcome.signError = it },
                onRequestSuccess = { hash, _ ->
                    outcome.succeeded = true
                    outcome.operationHash = hash
                },
                onRequestError = { outcome.requestError = it },
                evmReview = review
            )
        }
        if (outcome.signError == null && !outcome.succeeded && outcome.requestError == null) fail("no outcome was reported")
    }

    private fun seed(fill: Int) = ByteArray(32) { (it + fill).toByte() }

    // Each read gets its own keypair, as from KeyPairRepository: the caller owns it and wipes it.
    private fun Keypair.ownedCopy(): Keypair = BaseKeypair(privateKey.copyOf(), publicKey.copyOf())

    private fun MockKMatcherScope.sameBytes(expected: ByteArray) = match<ByteArray> { it.contentEquals(expected) }

    private fun results(): List<String?> = sessionClient.responses.map { response ->
        (response as WalletConnectResponse.Result).result
    }

    private fun singleResult(): String =
        requireNotNull((sessionClient.responses.single() as WalletConnectResponse.Result).result)

    private fun polkadotSignMessage(
        id: Long,
        address: String,
        message: String = "hello"
    ) = sessionRequest(
        id = id,
        method = "polkadot_signMessage",
        params = buildJsonObject {
            put("address", address)
            put("message", message)
        }.toString(),
        chainId = polkadotChain.caip2id
    )

    private fun typedDataJson(chainId: String) =
        """{"types":{"EIP712Domain":[{"name":"name","type":"string"},{"name":"version","type":"string"},""" +
            """{"name":"chainId","type":"uint256"},{"name":"verifyingContract","type":"address"}],""" +
            """"Person":[{"name":"name","type":"string"},{"name":"wallet","type":"address"}],""" +
            """"Mail":[{"name":"from","type":"Person"},{"name":"to","type":"Person"},{"name":"contents","type":"string"}]},""" +
            """"primaryType":"Mail","domain":{"name":"Ether Mail","version":"1","chainId":$chainId,""" +
            """"verifyingContract":"0xCcCCccccCCCCcCCCCCCcCcCccCcCCCcCcccccccC"},""" +
            """"message":{"from":{"name":"Cow","wallet":"0xCD2a3d9F938E13CD947Ec05AbC7FE734Df8DD826"},""" +
            """"to":{"name":"Bob","wallet":"0xbBbBBBBbbBBBbbbBbbBbbbbBBbBbbbbBbBbbBBbB"},"contents":"Hello, Bob!"}}"""

    private fun typedData(
        id: Long,
        address: String,
        chainId: String
    ) = sessionRequest(
        id = id,
        method = "eth_signTypedData_v4",
        params = buildJsonArray {
            add(address)
            add(typedDataJson(chainId))
        }.toString(),
        chainId = "eip155:1"
    )

    private fun polkadotTransaction(
        id: Long,
        address: String,
        genesisHash: String = "0x$POLKADOT_GENESIS",
        payloadAddress: String = address,
        chainId: String = polkadotChain.caip2id,
        era: String = "0xf500"
    ) = sessionRequest(
        id = id,
        method = "polkadot_signTransaction",
        params = buildJsonObject {
            put("address", address)
            put(
                "transactionPayload",
                buildJsonObject {
                    put("address", payloadAddress)
                    put("blockHash", "0x$BLOCK_HASH")
                    put("era", era)
                    put("genesisHash", genesisHash)
                    put("method", "0x0503008eaf04151687736326c9fea17e25fc5287613693c912909cb226aa4794f26a480700e40b5402")
                    put("nonce", "0x00000004")
                    put("specVersion", "0x00002468")
                    put("tip", "0x00000000000000000000000000000000")
                    put("transactionVersion", "0x0000000e")
                }
            )
        }.toString(),
        chainId = chainId
    )

    private fun ethTransaction(
        id: Long,
        from: String,
        extra: String = """"nonce":"0x4","gas":"0x5208","gasPrice":"0x2","""
    ) = sessionRequest(
        id = id,
        method = "eth_sendTransaction",
        params = """[{$extra "from": "$from", "to": "0x1111111111111111111111111111111111111111", "value": "0x1"}]""",
        chainId = "eip155:1"
    )

    private fun approveEvmAccount(keysRead: MutableList<Keypair> = mutableListOf()): String {
        val keypair = EthereumKeypairFactory.createWithPrivateKey(seed(3))
        val address = Credentials.create(keypair.privateKey.toHexString()).address
        sessionClient.activeSession = session("eip155:1:$address")
        coEvery { keypairProvider.getKeypairFor(ethereumChain, sameBytes(address.fromHex())) } answers {
            keypair.ownedCopy().also { keysRead += it }
        }
        coEvery { ethereumSource.prepareRawTransaction("1", any(), address, any()) } answers { Result.success(secondArg()) }
        return address
    }

    /** Records each broadcast and fails the next [failNextSends] of them like an unreachable node. */
    private class FakeTransactionSender : EvmTransactionSender {
        val sent = mutableListOf<String>()
        var failNextSends = 0

        /** Runs while the node is being reached, before the pre-send check. */
        var whileConnecting: () -> Unit = {}

        override suspend fun send(transaction: SignedRequest.Transaction, beforeSend: () -> Unit): String {
            whileConnecting()
            beforeSend()
            sent += transaction.signedTransaction
            if (failNextSends > 0) {
                failNextSends -= 1
                error("node unreachable")
            }
            return "0xhash${sent.size}"
        }
    }

    private companion object {
        const val BLOCK_HASH = "554d682a74099d05e8b7852d19c93b527b5fae1e9e1969f6e1b82a2f09a14cc9"
    }
}

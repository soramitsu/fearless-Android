package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import java.math.BigDecimal
import javax.inject.Inject
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.common.data.storage.pin.WalletViewOnlyAccess
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.utils.IrohaAddressCodec
import jp.co.soramitsu.common.utils.IrohaKeyDerivation
import jp.co.soramitsu.irohaconnect.api.IrohaNativePayments
import org.bouncycastle.math.ec.rfc8032.Ed25519

/**
 * Concrete wallet signer for the pinned test ledger. The audited release provider deliberately
 * continues to use UnavailableIrohaTransferSigner until independent activation criteria are met.
 */
internal class TairaPaymentSigner @Inject constructor(
    payments: IrohaNativePayments,
    preferences: Preferences
) : IrohaTransferSigner {
    val journal = IrohaPaymentJournal(preferences)
    private val network = UniversalWalletRegistry.taira
    private val codec = StagedIrohaTransferSigner(payments, ::signReviewedDigest)

    override suspend fun quoteNativeFee(request: IrohaTransferFeeRequest): BigDecimal {
        require(request.network == network)
        return codec.quoteNativeFee(request)
    }

    override suspend fun buildAndSignTransfer(request: IrohaTransferSigningRequest): IrohaSignedTransfer {
        WalletViewOnlyAccess.requireSigningAccess()
        require(request.networkId == network.networkId && request.chainId == network.chainId)
        require(request.network == "taira" && request.transactionMetadata.isEmpty())
        return codec.buildAndSignTransfer(request)
    }

    private fun signReviewedDigest(request: IrohaTransferSigningRequest, digest: ByteArray): ByteArray {
        WalletViewOnlyAccess.requireSigningAccess()
        val key = IrohaKeyDerivation.deriveAccount(request.mnemonicOrSeed, request.passphrase, request.derivationPath)
        try {
            require(key.publicKeyHex == request.signingPublicKeyHex)
            require(IrohaAddressCodec.encode(key.publicKeyHex, network.chainDiscriminant) == request.authority)
            WalletViewOnlyAccess.requireSigningAccess()
            // The static Ed25519 API does not retain a second seed in a private-key parameter object.
            val signature = ByteArray(Ed25519.SIGNATURE_SIZE)
            Ed25519.sign(key.privateKey, 0, digest, 0, digest.size, signature, 0)
            check(Ed25519.verify(signature, 0, key.publicKey, 0, digest, 0, digest.size))
            return signature
        } finally {
            key.privateKey.fill(0)
            key.chainCode.fill(0)
        }
    }
}

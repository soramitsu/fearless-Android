package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import java.math.BigDecimal
import jp.co.soramitsu.common.model.UniversalWalletDerivationPaths
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.irohaconnect.api.IrohaNativePayments
import jp.co.soramitsu.irohaconnect.api.IrohaNativePayments.Payment

/**
 * Deliberately unbound. Only the public payment fields cross the protocol boundary.
 * A reviewed key implementation and the separate Android release evidence are still required.
 */
internal class StagedIrohaTransferSigner(
    private val payments: IrohaNativePayments,
    private val signDigest: (IrohaTransferSigningRequest, ByteArray) -> ByteArray
) : IrohaTransferSigner {
    override suspend fun quoteNativeFee(request: IrohaTransferFeeRequest): BigDecimal =
        payments.quote(request.toPayment()).toBigDecimal()

    override suspend fun buildAndSignTransfer(request: IrohaTransferSigningRequest): IrohaSignedTransfer {
        require(request.transactionMetadata.isEmpty())
        val ledger = when (request.network) {
            "taira" -> UniversalWalletRegistry.taira
            "nexus" -> UniversalWalletRegistry.nexus
            else -> error("Unrecognized SORA network")
        }
        require(request.chainId == ledger.chainId && request.networkId == ledger.networkId)
        require(request.assetDefinitionId == ledger.nativeAsset.id)
        require(request.sourceAccountId == request.authority && request.sourceAssetId == "${ledger.nativeAsset.id}#${request.authority}")
        require(request.derivationPath == UniversalWalletDerivationPaths.IROHA_DEFAULT)
        val payment = IrohaTransferFeeRequest(
            ledger, request.authority, request.signingPublicKeyHex, request.destinationAccountId, request.amount
        ).toPayment()
        val signed = payments.prepare(payment, requireNotNull(request.approvedMaxFee)) { digest ->
            require(digest.size == 32)
            signDigest(request, digest)
        }
        return IrohaSignedTransfer(signed.bytes, signed.hashHex)
    }

    private fun IrohaTransferFeeRequest.toPayment() = Payment(
        network.networkId, network.chainDiscriminant, authority, signingPublicKeyHex, destinationAccountId, amount, network.nativeAsset.id
    )
}

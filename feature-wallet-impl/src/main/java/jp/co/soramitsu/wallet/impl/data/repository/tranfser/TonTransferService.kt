package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import android.annotation.SuppressLint
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.common.data.network.ton.AccountAddress
import jp.co.soramitsu.common.data.network.ton.AccountStatus
import jp.co.soramitsu.common.data.network.ton.EmulateMessageToWalletRequest
import jp.co.soramitsu.common.data.network.ton.EmulateMessageToWalletRequestParamsInner
import jp.co.soramitsu.common.data.network.ton.SendBlockchainMessageRequest
import jp.co.soramitsu.common.data.network.ton.totalFees
import jp.co.soramitsu.common.submission.PriorSendUnresolved
import jp.co.soramitsu.common.submission.PriorSendUnverified
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.common.submission.SendGateDecision
import jp.co.soramitsu.common.submission.SendOutcomeUnknown
import jp.co.soramitsu.common.utils.TON_BASE_FORWARD_AMOUNT
import jp.co.soramitsu.common.utils.base64
import jp.co.soramitsu.common.utils.putTransferParams
import jp.co.soramitsu.common.utils.toWalletAddress
import jp.co.soramitsu.common.utils.tonAccountId
import jp.co.soramitsu.common.utils.v4r2tonAddress
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.core.models.ChainAssetType
import jp.co.soramitsu.core.utils.utilityAsset
import jp.co.soramitsu.coredb.model.cache.CachedNumericState
import jp.co.soramitsu.coredb.dao.AssetDao
import jp.co.soramitsu.fearless_utils.encrypt.ton.TonEd25519
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import jp.co.soramitsu.runtime.multiNetwork.chain.ton.TonWalletContract
import jp.co.soramitsu.runtime.multiNetwork.chain.ton.V4R2WalletContract
import jp.co.soramitsu.runtime.multiNetwork.chain.ton.getCommentForwardPayload
import jp.co.soramitsu.runtime.multiNetwork.chain.ton.isValidTonAddress
import jp.co.soramitsu.runtime.multiNetwork.chain.ton.isBounce
import jp.co.soramitsu.runtime.multiNetwork.chain.ton.newWalletQueryId
import jp.co.soramitsu.runtime.multiNetwork.chain.ton.storeMaybeRef
import jp.co.soramitsu.runtime.multiNetwork.chain.ton.unicodeToPunycode
import jp.co.soramitsu.wallet.impl.data.network.blockchain.TonPendingSend
import jp.co.soramitsu.wallet.impl.data.network.blockchain.TonSendJournal
import jp.co.soramitsu.wallet.impl.domain.model.TonTransferParams
import jp.co.soramitsu.wallet.impl.domain.model.Transfer
import jp.co.soramitsu.wallet.impl.domain.model.amountFromPlanks
import jp.co.soramitsu.wallet.impl.domain.model.planksFromAmount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.ton.bitstring.BitString
import org.ton.block.AddrNone
import org.ton.block.AddrStd
import org.ton.block.Coins
import org.ton.block.Either
import org.ton.block.ExtInMsgInfo
import org.ton.block.Maybe
import org.ton.block.Message
import org.ton.block.MessageRelaxed
import org.ton.block.MsgAddressInt
import org.ton.block.StateInit
import org.ton.cell.Cell
import org.ton.cell.CellBuilder
import org.ton.cell.buildCell
import org.ton.contract.wallet.MessageData
import org.ton.contract.wallet.WalletTransfer
import org.ton.tlb.CellRef
import org.ton.tlb.constructor.AnyTlbConstructor
import org.ton.tlb.storeRef
import org.ton.tlb.storeTlb
import java.math.BigDecimal
import java.math.BigInteger

private const val KEYPAIR_REQUIRED_MESSAGE = "Ton keypair is required for ton transfers"

class TonTransferService(
    private val chain: Chain,
    private val keyPairRepository: KeypairProvider,
    private val accountRepository: AccountRepository,
    private val tonRemoteSource: TonRemoteSource,
    private val assetDao: AssetDao,
    /** Keeps the wallet's last message until its outcome is known; without it a message is sent unrecorded. */
    private val sendJournal: TonSendJournal? = null
) : TransferService {

    @SuppressLint("LogNotTimber")
    override suspend fun getTransferFee(transfer: Transfer): BigDecimal = withContext(Dispatchers.Default) {
        val selectedMetaAccount = async { accountRepository.getSelectedMetaAccount() }
        val metaAccount = selectedMetaAccount.await()
        val tonPublicKey = metaAccount.tonPublicKey ?: throw IllegalStateException(KEYPAIR_REQUIRED_MESSAGE)
        val senderAccountId = tonPublicKey.tonAccountId(chain.isTestNet)

        requireMatchingSender(transfer, tonPublicKey, senderAccountId)

        val utilityAsset = chain.utilityAsset ?: throw IllegalStateException(
            "Can't find utility asset for ${chain.name}"
        )

        val tonAsset = assetDao.getAsset(metaAccount.id, tonPublicKey, chain.id, utilityAsset.id)

        if (transfer.chainAsset.type == ChainAssetType.Jetton) {
            val free = (tonAsset?.asset?.free as? CachedNumericState.Known<BigInteger>)?.value
                ?.takeIf { it.signum() >= 0 }
                ?: error("TON fee balance is unavailable")
            if (free == BigInteger.ZERO) {
                throw RuntimeException("Can't calculate fee: Not enough tokens for fee")
            }
        }

        val senderSmartContract = V4R2WalletContract(tonPublicKey)

        val seqnoDeferred = async { tonRemoteSource.getSeqno(chain, senderAccountId) }

        // Fee estimation signs with an all-zero key.
        val fakePrivateKey = ByteArray(TonEd25519.KEY_SIZE_BYTES)

        val customPayloadStateInit = when (transfer.chainAsset.type) {
            ChainAssetType.Normal -> {
                null
            }
            ChainAssetType.Jetton -> {
                null
            }
            else -> {
                null
            }
        }

        val seqno = seqnoDeferred.await()

        val stateInit = if (0 >= seqno) {
            customPayloadStateInit ?: senderSmartContract.stateInit
        } else {
            customPayloadStateInit
        }

        val fakeRecipientAddress = V4R2WalletContract(TonEd25519.publicKey(fakePrivateKey)).address.toWalletAddress(chain.isTestNet)

        val transferUnsignedBody = createUnsignedBody(
            transfer.copy(recipient = fakeRecipientAddress),
            stateInit,
            seqno,
            senderSmartContract,
            senderAccountId
        )
        val info = ExtInMsgInfo(
            src = AddrNone,
            dest = senderSmartContract.address,
            importFee = Coins()
        )

        val init = if (seqno == 0) {
            stateInit
        } else null

        val maybeStateInit = run {
            val either = init?.let {
                val ref = CellRef(it)

                Either.of<StateInit, CellRef<StateInit>>(null, ref)
            }
            Maybe.of(either)
        }
        val transferUnsignedBodyMessage = transferUnsignedBody.hash().toByteArray()
        val signature = BitString(TonEd25519.sign(fakePrivateKey, transferUnsignedBodyMessage))

        val transferBody = CellBuilder.createCell {
            storeBits(signature)
            storeBits(transferUnsignedBody.bits)
            storeRefs(transferUnsignedBody.refs)
        }

        val body = Either.of<Cell, CellRef<Cell>>(null, CellRef(transferBody))
        val message =  Message(
            info = info,
            init = maybeStateInit,
            body = body
        )

        val transferMessageCell = buildCell {
            storeTlb(Message.tlbCodec(AnyTlbConstructor), message)
        }
        val transferMessageCellBase64 = transferMessageCell.base64()

        val params = listOf(EmulateMessageToWalletRequestParamsInner(senderSmartContract.getAccountId(chain.isTestNet),2_000_000_000))
        val request = EmulateMessageToWalletRequest(transferMessageCellBase64, params, false)
        val fees = try {
            tonRemoteSource.emulateBlockchainMessageRequest(chain, request).totalFees
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Throwable) {
            val account = tonRemoteSource.loadAccountData(
                chain,
                senderAccountId
            )
            val initializedAccount =
                account.status != AccountStatus.uninit && account.status != AccountStatus.nonexist

            if (initializedAccount.not()) {
                throw NotInitializedTonAccountException()
            } else {
                throw RuntimeException("Something went wrong")
            }
        }

        requireNotNull(chain.utilityAsset?.amountFromPlanks(fees))
    }

    override fun observeTransferFee(transfer: Transfer): Flow<BigDecimal> {
        return flow {
            val fee =  getTransferFee(transfer)

            emit(fee)
        }
    }

    /**
     * One unresolved message per wallet and network ([decideTonSend]): the message is kept before a node sees it; a
     * failed broadcast is in doubt ([SendOutcomeUnknown]); while it can still be processed only that message goes out
     * again, and afterwards the user is told once that it was processed ([PriorSendWentThrough]) or that nothing proves
     * what became of it ([PriorSendUnverified]).
     */
    override suspend fun transfer(transfer: Transfer): String = withContext(Dispatchers.Default) {
        val selectedMetaAccount = async { accountRepository.getSelectedMetaAccount() }
        val metaAccount = selectedMetaAccount.await()
        val tonPublicKey = metaAccount.tonPublicKey ?: throw IllegalStateException(KEYPAIR_REQUIRED_MESSAGE)
        val senderAccountId = tonPublicKey.tonAccountId(chain.isTestNet)

        requireMatchingSender(transfer, tonPublicKey, senderAccountId)
        require(transfer.recipient.isValidTonAddress(chain.isTestNet)) { "Invalid TON recipient for this network" }

        val journal = sendJournal ?: return@withContext signTransfer(transfer, tonPublicKey, senderAccountId).let { signed ->
            tonRemoteSource.sendBlockchainMessage(chain, SendBlockchainMessageRequest(signed.boc))
            signed.hash
        }
        journal.withSender(chain.id, senderAccountId) {
            val intent = TonSendJournal.intentOf(
                WALLET_INTENT, chain.id, transfer.chainAsset.id, transfer.recipient.trim(), transfer.amountInPlanks.toString(),
                (transfer.additionalParams as? TonTransferParams)?.comment.orEmpty()
            )
            val (decision, record, seqno) = journal.admit(chain.id, senderAccountId, intent, { nodeNow(senderAccountId) }) {
                tonRemoteSource.getSeqno(chain, senderAccountId)
            }
            when (decision.action) {
                SendGateDecision.Action.ALREADY_SENT -> throw PriorSendWentThrough(requireNotNull(decision.hash))
                SendGateDecision.Action.OUTCOME_UNKNOWN -> throw PriorSendUnverified(requireNotNull(decision.hash))
                // A TON record is never cancelled: that is an EVM decision.
                SendGateDecision.Action.REFUSE, SendGateDecision.Action.CANCELLED -> throw PriorSendUnresolved()
                SendGateDecision.Action.RESEND_SAME -> broadcast(journal, requireNotNull(record))
                SendGateDecision.Action.SEND -> {
                    val signed = signTransfer(transfer, tonPublicKey, senderAccountId, seqno)
                    journal.keep(chain.id, senderAccountId, intent, signed)
                    broadcast(journal, signed)
                }
            }
        }
    }

    /** Anything but a node's acceptance leaves the message in doubt: it may still be processed. */
    private suspend fun broadcast(journal: TonSendJournal, message: TonPendingSend): String {
        try {
            tonRemoteSource.sendBlockchainMessage(chain, SendBlockchainMessageRequest(message.boc))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw SendOutcomeUnknown(message.hash)
        }
        journal.accepted(message.boc)
        return message.hash
    }

    private suspend fun nodeNow(senderAccountId: String): Long =
        runCatching { tonRemoteSource.getRawTime(chain, senderAccountId).toLong() }
            .onFailure { if (it is CancellationException) throw it }.getOrNull()
            ?: (System.currentTimeMillis() / MILLIS_PER_SECOND)

    /**
     * Signs [transfer] with [admittedSeqno], the reading that let it go, or the wallet's current seqno when nothing was
     * recorded; the intent of the returned record is left empty.
     */
    private suspend fun signTransfer(
        transfer: Transfer,
        tonPublicKey: ByteArray,
        senderAccountId: String,
        admittedSeqno: Int? = null
    ): TonPendingSend = coroutineScope {
        val senderSmartContract = V4R2WalletContract(tonPublicKey)
        val seqnoDeferred = async { admittedSeqno ?: tonRemoteSource.getSeqno(chain, senderAccountId) }
        val validUntil = nodeNow(senderAccountId) + VALID_FOR_SECONDS

        val keypair =
            keyPairRepository.getKeypairFor(chain, tonPublicKey)
        val privateKey = TonEd25519.privateKeyOf(keypair.privateKey)

        val seqno = seqnoDeferred.await()

        val customPayloadStateInit = when (transfer.chainAsset.type) {
            ChainAssetType.Normal -> {
                null
            }
            ChainAssetType.Jetton -> {
                null
            }
            else -> {
                null
            }
        }

        val stateInit = if (seqno == 0) {
            customPayloadStateInit ?: senderSmartContract.stateInit
        } else {
            customPayloadStateInit
        }

        val transferUnsignedBody = createUnsignedBody(transfer, stateInit, seqno, senderSmartContract, senderAccountId, validUntil)

        val info = ExtInMsgInfo(
            src = AddrNone,
            dest = senderSmartContract.address,
            importFee = Coins()
        )

        val init = if (seqno == 0) {
            stateInit
        } else null

        val maybeStateInit = run {
            val either = init?.let {
                val ref = CellRef(it)

                Either.of<StateInit, CellRef<StateInit>>(null, ref)
            }
            Maybe.of(either)
        }

        val signature = try {
            BitString(TonEd25519.sign(privateKey, transferUnsignedBody.hash().toByteArray()))
        } finally {
            privateKey.fill(0)
        }
        val transferBody = CellBuilder.createCell {
            storeBits(signature)
            storeBits(transferUnsignedBody.bits)
            storeRefs(transferUnsignedBody.refs)
        }

        val body = Either.of<Cell, CellRef<Cell>>(null, CellRef(transferBody))
        val message =  Message(
            info = info,
            init = maybeStateInit,
            body = body
        )

        val transferMessageCell = buildCell {
            storeTlb(Message.tlbCodec(AnyTlbConstructor), message)
        }
        val transferMessageCellBase64 = transferMessageCell.base64()
        val hashHex = transferMessageCell.hash().toHex().lowercase()
        return@coroutineScope TonPendingSend(
            intent = "",
            boc = transferMessageCellBase64,
            hash = hashHex,
            seqno = seqno,
            validUntil = validUntil
        )
    }

    private fun requireMatchingSender(transfer: Transfer, tonPublicKey: ByteArray, senderAccountId: String) {
        require(transfer.chainAsset.chainId == chain.id && transfer.chainAsset.isTestNet == chain.isTestNet) {
            "TON asset does not match the selected network"
        }
        val sender = transfer.sender.trim()
        val matchesSelectedAccount =
            sender == tonPublicKey.v4r2tonAddress(chain.isTestNet) ||
                sender == tonPublicKey.v4r2tonAddress(chain.isTestNet, bounceable = true) ||
                sender.equals(senderAccountId, ignoreCase = true)

        require(matchesSelectedAccount) {
            "Transfer sender does not match selected TON account"
        }
    }

    private suspend fun createUnsignedBody(
        transfer: Transfer,
        stateInit: StateInit?,
        seqno: Int,
        senderSmartContract: V4R2WalletContract,
        senderAccountId: String,
        signedValidUntil: Long? = null
    ): Cell = coroutineScope {
        val validUntilDeferred = async { signedValidUntil ?: (nodeNow(senderAccountId) + VALID_FOR_SECONDS) }

        val normalizedRecipientAccountId = if (transfer.recipient.endsWith(".ton")) {
            transfer.recipient.lowercase().trim().unicodeToPunycode()
        } else if(transfer.recipient.isEmpty()) {
            TonEd25519.publicKey(TonEd25519.generatePrivateKey()).v4r2tonAddress(chain.isTestNet)
        } else {
            transfer.recipient
        }
        val recipientAccountDataDeferred =
            async { tonRemoteSource.loadAccountData(chain, normalizedRecipientAccountId) }
        val validUntil = validUntilDeferred.await()
        val recipientAccountData =  recipientAccountDataDeferred.await()

        val sendMode = 3 // todo //if (max && isTon) (TonSendMode.CARRY_ALL_REMAINING_BALANCE.value + TonSendMode.IGNORE_ERRORS.value) else (TonSendMode.PAY_GAS_SEPARATELY.value + TonSendMode.IGNORE_ERRORS.value)

        val walletTransfer = WalletTransfer {
            this.bounceable = isBounce(transfer.recipient, recipientAccountData)

            val stateInitRef = stateInit?.let { CellRef.valueOf(CellBuilder.createCell {
                storeTlb(StateInit.tlbCodec(), senderSmartContract.stateInit)
            },StateInit) }
            this.messageData = MessageData.Raw(body(transfer, senderSmartContract.address) ?: Cell.empty(), stateInitRef)

            this.sendMode = sendMode
            if (transfer.chainAsset.type == ChainAssetType.Jetton) {
                // Gas is paid in Toncoin: the jetton's own precision (6 for USD₮) must not scale it.
                val baseForwardAmountInPlanks = requireNotNull(chain.utilityAsset).planksFromAmount(TON_BASE_FORWARD_AMOUNT)
                val jettonWalletAddress = getJettonWalletAddress(senderSmartContract, transfer)
                this.coins = Coins.ofNano(baseForwardAmountInPlanks)
                this.destination = AddrStd.parse(jettonWalletAddress.address)
            } else if(transfer.chainAsset.type == ChainAssetType.Normal) {
                this.coins = Coins.ofNano(transfer.amountInPlanks)
                this.destination = AddrStd(normalizedRecipientAccountId)
            }
        }


        return@coroutineScope CellBuilder.createCell {
            storeUInt(senderSmartContract.walletId, 32)
            putTransferParams(seqno, validUntil)
            storeUInt(0, 8)
            storeUInt(sendMode, 8)
            val intMsg = CellRef(TonWalletContract.createIntMsg(walletTransfer))
            storeRef(MessageRelaxed.tlbCodec(AnyTlbConstructor), intMsg)
        }
    }

    private suspend fun getJettonWalletAddress(senderSmartContract: V4R2WalletContract, transfer: Transfer): AccountAddress {
        val jettons = tonRemoteSource.loadJettonBalances(chain, senderSmartContract.getAccountId(chain.isTestNet))
        val transferringJetton = jettons.balances.find { it.jetton.address == transfer.chainAsset.id }
        return transferringJetton?.walletAddress ?: throw RuntimeException("Cannot find jetton (${transfer.chainAsset.name}) wallet address")
    }

    private fun body(transfer: Transfer, senderSmartContractAddrStd: AddrStd): Cell? {
        val jettonTransferOpCode = 0xf8a7ea5
        val randomQueryId = newWalletQueryId()
        val amount = Coins.ofNano(transfer.amountInPlanks)
        val recipient = MsgAddressInt.parse(transfer.recipient)
        val transferParams = transfer.additionalParams as? TonTransferParams

        return if(transfer.chainAsset.type == ChainAssetType.Jetton) {
            val commentPayload = getCommentForwardPayload(transferParams?.comment)

            buildCell {
                storeUInt(jettonTransferOpCode, 32)
                storeUInt(randomQueryId, 64)
                storeTlb(Coins, amount)
                storeTlb(MsgAddressInt, recipient)
                storeTlb(MsgAddressInt, senderSmartContractAddrStd)
                storeBit(false)//customPayload
                storeTlb(Coins, Coins.ofNano(1L))
                storeMaybeRef(commentPayload)
            }
        } else if (transferParams?.comment.isNullOrBlank()) {
            null
        } else {
            getCommentForwardPayload(transferParams!!.comment!!)
        }
    }
}

private const val WALLET_INTENT = "wallet"
private const val VALID_FOR_SECONDS = 5 * 30L
private const val MILLIS_PER_SECOND = 1000L

class NotInitializedTonAccountException: Throwable()

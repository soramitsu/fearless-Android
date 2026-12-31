package jp.co.soramitsu.wallet.impl.data.historySource

import jp.co.soramitsu.common.data.model.CursorPage
import jp.co.soramitsu.common.data.network.ton.AccountEventAction
import jp.co.soramitsu.common.utils.toUserFriendly
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.core.models.ChainAssetType
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import jp.co.soramitsu.runtime.multiNetwork.chain.ton.V4R2WalletContract
import jp.co.soramitsu.fearless_utils.runtime.AccountId
import jp.co.soramitsu.wallet.impl.domain.interfaces.TransactionFilter
import jp.co.soramitsu.wallet.impl.domain.model.Operation
import kotlin.math.abs
import kotlin.time.DurationUnit
import kotlin.time.toDuration

class TonHistorySource(
    private val tonRemoteSource: TonRemoteSource,
    private val historyUrl: String
) : HistorySource {

    override suspend fun getOperations(
        pageSize: Int,
        cursor: String?,
        filters: Set<TransactionFilter>,
        accountId: AccountId,
        chain: Chain,
        chainAsset: Asset,
        accountAddress: String
    ): CursorPage<Operation> {
        val contract = V4R2WalletContract(accountId)
        val (beforeLt, beforeHash) = if (cursor.isNullOrBlank()) {
            null to null
        } else {
            val trimmedCursor = cursor.trim()
            val separator = trimmedCursor.indexOf(':')
            if (separator <= 0 || separator >= trimmedCursor.lastIndex) {
                trimmedCursor.toLongOrNull() to null
            } else {
                val lt = trimmedCursor.substring(0, separator).toLongOrNull()
                val hash = trimmedCursor.substring(separator + 1).trim().takeIf { it.isNotEmpty() }
                lt to hash
            }
        }
        val accountEvents = tonRemoteSource.getAccountEvents(
            chain = chain,
            historyUrl = historyUrl,
            accountId = contract.getAccountId(chain.isTestNet),
            beforeLt = beforeLt,
            beforeHash = beforeHash,
            limit = pageSize
        )

        val nextCursor = accountEvents.events.minByOrNull { it.timestamp }?.let { oldestEvent ->
            val trimmedEventId = oldestEvent.eventId.trim()
            val eventIdLt = trimmedEventId.substringBefore(':').toLongOrNull()
            val hasHashPart = trimmedEventId.substringAfter(':', missingDelimiterValue = "").isNotBlank()

            when {
                eventIdLt != null && hasHashPart -> trimmedEventId
                else -> oldestEvent.lt.toString()
            }
        }

        val filteredActions = if (chainAsset.type == ChainAssetType.Normal) {
            accountEvents.events.filter { event -> event.actions.any { !it.isJetton() } }
        } else {
            accountEvents.events.filter { event -> event.actions.any { it.isJetton() } }
        }

        val mappedEvents = filteredActions.map { event -> kotlin.runCatching {
            val fee = if (0 > event.extra) {
                abs(event.extra)
            } else {
                0
            }.toBigInteger()
            val mappedActions = event.actions.mapIndexedNotNull { index, action ->
                val status = when {
                    action.status == AccountEventAction.Status.failed -> {
                        Operation.Status.FAILED
                    }
                    action.status == AccountEventAction.Status.ok -> {
                        Operation.Status.COMPLETED
                    }
                    event.inProgress -> {
                        Operation.Status.PENDING
                    }
                    else -> Operation.Status.PENDING
                }

                val operation = when {
                    action.tonTransfer != null -> {
                        if (!filters.contains(TransactionFilter.TRANSFER)) return@mapIndexedNotNull null

                        val tonTransfer = action.tonTransfer!!

                        Operation.Type.Transfer(
                            hash = event.eventId,
                            myAddress = accountAddress,
                            amount = tonTransfer.amount.toBigInteger(),
                            receiver = tonTransfer.recipient.address.toUserFriendly(
                                wallet = tonTransfer.recipient.isWallet,
                                testnet = chain.isTestNet
                            ),
                            sender = tonTransfer.sender.address.toUserFriendly(
                                wallet = tonTransfer.sender.isWallet,
                                testnet = chain.isTestNet
                            ),
                            status = status,
                            fee = fee
                        )
                    }

                    action.jettonTransfer != null && action.jettonTransfer!!.jetton.address == chainAsset.id -> {
                        if (!filters.contains(TransactionFilter.TRANSFER)) return@mapIndexedNotNull null

                        val jettonTransfer = action.jettonTransfer!!
                        Operation.Type.Transfer(
                            hash = event.eventId,
                            myAddress = accountAddress,
                            amount = jettonTransfer.amount.toBigInteger(),
                            receiver = jettonTransfer.recipient?.address?.toUserFriendly(
                                wallet = jettonTransfer.recipient?.isWallet ?: true,
                                testnet = chain.isTestNet
                            ).orEmpty(),
                            sender = jettonTransfer.sender?.address?.toUserFriendly(
                                wallet = jettonTransfer.sender?.isWallet ?: true,
                                testnet = chain.isTestNet
                            ).orEmpty(),
                            status = status,
                            fee = fee
                        )
                    }

                    // Another jetton's transfer is not part of this jetton's history.
                    action.jettonTransfer != null && chainAsset.type == ChainAssetType.Jetton -> return@mapIndexedNotNull null

                    else -> {
                        if (!filters.contains(TransactionFilter.EXTRINSIC) && action.type !in listOf(AccountEventAction.Type.tonTransfer, AccountEventAction.Type.jettonTransfer)) {
                            return@mapIndexedNotNull null
                        }
                        Operation.Type.Extrinsic(
                            hash = event.eventId,
                            module = "",
                            call = (action.type ?: AccountEventAction.Type.unknown).value,
                            fee = fee,
                            status = status
                        )
                    }
                }

                Operation(
                    id = "${event.eventId}:${index}",
                    address = accountAddress,
                    time = event.timestamp.toDuration(DurationUnit.SECONDS).inWholeMilliseconds + index, //for sorting
                    chainAsset = chainAsset,
                    type = operation,
                )
            }
            mappedActions
        } }
        // One unreadable event does not hide the others, but a page of them is a failure and not an empty history.
        if (mappedEvents.isNotEmpty() && mappedEvents.all { it.isFailure }) mappedEvents.first().getOrThrow()

        return CursorPage(nextCursor, mappedEvents.flatMap { it.getOrDefault(emptyList()) })
    }
}

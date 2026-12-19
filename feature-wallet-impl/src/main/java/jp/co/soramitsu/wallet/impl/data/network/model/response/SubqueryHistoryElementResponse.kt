package jp.co.soramitsu.wallet.impl.data.network.model.response

import java.math.BigInteger

class SubqueryHistoryElementResponse(val query: Query) {
    class Query(val historyElements: HistoryElements) {

        class HistoryElements(val nodes: Array<Node>, val pageInfo: PageInfo) {
            // Other event types can have all three requested payloads absent.
            val operationNodes: List<Node>
                get() = nodes.filter { it.reward != null || it.transfer != null || it.extrinsic != null }

            class PageInfo(
                val startCursor: String,
                val endCursor: String?
            )

            class Node(
                val id: String,
                val timestamp: String,
                val address: String,
                val reward: Rewards?,
                val transfer: Transfer?,
                val extrinsic: Extrinsic?
            ) {
                class Rewards(
                    val era: Int,
                    val amount: BigInteger,
                    val isReward: Boolean,
                    val validator: String,
                    val assetId: String?
                )

                class Transfer(
                    val amount: BigInteger,
                    val to: String,
                    val from: String,
                    val fee: BigInteger,
                    val block: String,
                    val success: Boolean,
                    val extrinsicHash: String?, // nullable because not all transfers have a hash on SubQuery
                    val assetId: String?
                )

                class Extrinsic(
                    val hash: String,
                    val module: String,
                    val call: String,
                    val fee: BigInteger,
                    val success: Boolean,
                    val assetId: String?
                )
            }
        }
    }
}

package jp.co.soramitsu.wallet.impl.data.network.model.request

import android.annotation.SuppressLint
import jp.co.soramitsu.wallet.impl.data.network.model.request.SubqueryExpressions.and
import jp.co.soramitsu.wallet.impl.data.network.model.request.SubqueryExpressions.anyOf
import jp.co.soramitsu.wallet.impl.data.network.model.request.SubqueryExpressions.not
import jp.co.soramitsu.wallet.impl.data.network.model.request.SubqueryExpressions.or
import jp.co.soramitsu.wallet.impl.data.network.model.response.SubqueryHistoryElementResponse.Query.HistoryElements
import jp.co.soramitsu.wallet.impl.domain.interfaces.TransactionFilter
import jp.co.soramitsu.wallet.impl.domain.interfaces.allFiltersIncluded
import java.util.concurrent.TimeUnit

private class ModuleRestriction(
    val moduleName: String,
    val restrictedCalls: List<String>
)

private val EXTRINSIC_RESTRICTIONS = listOf(
    ModuleRestriction(
        moduleName = "balances",
        restrictedCalls = listOf(
            "transfer",
            "transferKeepAlive",
            "forceTransfer"
        )
    )
)

// These providers return reward-only rows even for assets without in-app staking.
private val novaHistoryUrls = setOf(
    "https://subquery-history-kusama-ah-prod.novasama-tech.org",
    "https://subquery-history-astar-prod.novasama-tech.org",
    "https://subquery-history-hydra-prod.novasama-tech.org",
    "https://subquery-history-bifrost-polkadot-prod.novasama-tech.org"
)

/** Limit the initial search only when it yields a full page and a cursor into older history. */
internal suspend fun loadSubqueryHistoryPage(
    url: String,
    pageSize: Int,
    cursor: String?,
    requestRewards: Boolean,
    fetch: suspend (includeRewards: Boolean, newerThan: Long?) -> HistoryElements
): HistoryElements {
    val novaHistory = url in novaHistoryUrls
    if (novaHistory && cursor == null) {
        val yesterday = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()) - TimeUnit.DAYS.toSeconds(1)
        val recent = fetch(true, yesterday)
        if (recent.nodes.size == pageSize && !recent.pageInfo.endCursor.isNullOrEmpty()) return recent
    }
    return fetch(requestRewards || novaHistory, null)
}

class SubqueryHistoryRequest(
    accountAddress: String,
    pageSize: Int = 1,
    cursor: String? = null,
    filters: Set<TransactionFilter>,
    requestRewards: Boolean,
    newerThan: Long? = null
) {
    val query = """
    {
        query {
            historyElements(
                after: ${if (cursor == null) null else "\"$cursor\""},
                first: $pageSize,
                orderBy: TIMESTAMP_DESC,
                filter: {
                    address:{ equalTo: "$accountAddress"},
                    ${newerThan?.let { "timestamp:{ greaterThan: \"$it\" }," }.orEmpty()}
                    ${filters.toQueryFilter()}
                }
            ) {
                pageInfo {
                    startCursor,
                    endCursor
                },
                nodes {
                    id
                    timestamp
                    address
                    ${if (requestRewards) "reward" else ""}
                    extrinsic
                    transfer
                }
            }
        }
    }

    """.trimIndent()

    /*
        or: [ {transfer: { notEqualTo: "null"} },  {extrinsic: { notEqualTo: "null"} } ]
     */
    private fun Set<TransactionFilter>.toQueryFilter(): String {
        // optimize query in case all filters are on
        if (allFiltersIncluded()) {
            return ""
        }

        val typeExpressions = map {
            if (it == TransactionFilter.EXTRINSIC) {
                createExtrinsicExpression()
            } else {
                hasType(it.filterName)
            }
        }

        val result = anyOf(typeExpressions)

        return result
    }

    private fun createExtrinsicExpression(): String {
        val exists = hasType(TransactionFilter.EXTRINSIC.filterName)

        val restrictedModulesList = EXTRINSIC_RESTRICTIONS.map {
            val restrictedCallsExpressions = it.restrictedCalls.map(::callNamed)

            and(
                moduleNamed(it.moduleName),
                anyOf(restrictedCallsExpressions)
            )
        }

        val hasRestrictedModules = or(restrictedModulesList)

        return and(
            exists,
            not(hasRestrictedModules)
        )
    }

    private fun callNamed(callName: String) = "extrinsic: {contains: {call: \"$callName\"}}"
    private fun moduleNamed(moduleName: String) = "extrinsic: {contains: {module: \"$moduleName\"}}"
    private fun hasType(typeName: String) = "$typeName: {isNull: false}"

    private val TransactionFilter.filterName
        @SuppressLint("DefaultLocale")
        get() = name.lowercase()
}

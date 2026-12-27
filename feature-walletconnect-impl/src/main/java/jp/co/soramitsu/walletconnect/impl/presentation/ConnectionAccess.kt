package jp.co.soramitsu.walletconnect.impl.presentation

import co.jp.soramitsu.feature_walletconnect_impl.R
import co.jp.soramitsu.walletconnect.model.WalletConnectProposal
import co.jp.soramitsu.walletconnect.model.WalletConnectSessionNamespace
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.account.api.domain.model.address
import jp.co.soramitsu.common.compose.component.InfoItemSetViewState
import jp.co.soramitsu.common.compose.component.InfoItemViewState
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.walletconnect.impl.presentation.WalletConnectInteractorImpl.Companion.signableMethods

/** Preview and approval use the same selected accounts, namespace merge and method filter. */
internal fun approvalNamespaces(
    proposal: WalletConnectProposal,
    selectedWalletIds: Set<Long>,
    selectedOptionalChainIds: Set<String>,
    chains: List<Chain>,
    allMetaAccounts: List<MetaAccount>
): Map<String, WalletConnectSessionNamespace> {
    val required = proposal.requiredNamespaces
    val optional = proposal.optionalNamespaces
    val selected = required.values.flatMap { it.chains.orEmpty() } +
        optional.values.flatMap { it.chains.orEmpty() }.filter { it in selectedOptionalChainIds }
    val wallets = allMetaAccounts.associateBy { it.id }
    val byChain = selected.distinct().associateWith { id ->
        val family = id.substringBefore(':')
        val scopes = listOfNotNull(
            required[family], required[id],
            optional[family]?.takeIf { id in selectedOptionalChainIds },
            optional[id]?.takeIf { id in selectedOptionalChainIds }
        ).filter { id in it.chains.orEmpty() }
        val network = chains.firstOrNull { it.caip2id == id }
        val supported = signableMethods(family)
        WalletConnectSessionNamespace(
            chains = listOf(id),
            accounts = selectedWalletIds.mapNotNull { walletId ->
                network?.let { wallets[walletId]?.address(it) }?.let { "$id:$it" }
            }.distinct(),
            methods = scopes.flatMap { it.methods }.distinct().filter { it in supported },
            events = scopes.flatMap { it.events }.distinct()
        )
    }

    // A family-level method applies to every account in the entry. Split different permissions by CAIP-2.
    return buildMap {
        for ((family, ids) in byChain.keys.groupBy { it.substringBefore(':') }) {
            val grants = ids.map { byChain.getValue(it) }
            val first = grants.first()
            if (grants.all { it.methods.toSet() == first.methods.toSet() && it.events.toSet() == first.events.toSet() }) {
                put(family, first.copy(chains = ids, accounts = grants.flatMap { it.accounts }))
            } else {
                ids.forEach { id -> put(id, byChain.getValue(id)) }
            }
        }
    }
}

/** Keep each permission with the networks and addresses it actually applies to. */
internal fun connectionAccess(
    namespaces: Map<String, WalletConnectSessionNamespace>,
    chains: List<Chain>,
    resources: ResourceManager,
    proposal: Boolean
): InfoItemSetViewState? {
    if (namespaces.isEmpty()) return null
    val rows = namespaces.map { (namespace, scope) ->
        val networks = (scope.chains.orEmpty() + scope.accounts.map { it.substringBeforeLast(':') }).distinct()
        val names = networks.joinToString { id -> chains.find { it.caip2id == id }?.name ?: id }
        val methods = scope.methods
        val lines = buildList {
            if (scope.accounts.isEmpty()) {
                add(resources.getString(R.string.access_no_accounts))
            } else {
                addAll(scope.accounts.distinct())
            }
            if ("eth_sendTransaction" in methods) add(resources.getString(R.string.access_send))
            if ("eth_signTransaction" in methods || "polkadot_signTransaction" in methods) {
                add(resources.getString(R.string.access_sign_tx))
            }
            if (methods.any { it in setOf("personal_sign", "eth_sign", "polkadot_signMessage") }) {
                add(resources.getString(R.string.access_message))
            }
            if ("eth_signTypedData" in methods || "eth_signTypedData_v4" in methods) {
                add(resources.getString(R.string.access_typed))
            }
            if (scope.events.isNotEmpty()) add(resources.getString(R.string.access_events) + " · " + scope.events.distinct().joinToString())
            if (methods.isNotEmpty()) add(resources.getString(R.string.connection_methods) + " · " + methods.distinct().joinToString())
        }
        InfoItemViewState(names.ifEmpty { namespace }, lines.joinToString("\n"))
    }
    return InfoItemSetViewState(
        title = resources.getString(if (proposal) R.string.access_selected else R.string.access_session),
        infoItems = rows
    )
}

package jp.co.soramitsu.walletconnect.impl.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Reads and checks what dApps send. Every reader throws [WcProtocolException] with the code to answer. */
internal object WcPayloads {

    fun metadata(element: JsonElement?): WcStoredMetadata {
        val metadata = element as? JsonObject ?: invalid("The dApp sent no metadata")
        val url = metadata.string("url")?.trim().orEmpty()
        if (url.length > WcLimits.MAX_URL_LENGTH) invalid("The dApp URL is too long")
        val icons = (metadata["icons"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.takeIf { icon -> icon.isString }?.content?.trim() }
            .filter { it.length <= WcLimits.MAX_URL_LENGTH && (it.startsWith("https://") || it.startsWith("http://")) }
            .take(WcLimits.MAX_ICONS)
        return WcStoredMetadata(
            name = WcLimits.displayText(metadata.string("name").orEmpty(), WcLimits.MAX_NAME_DISPLAY_LENGTH),
            description = WcLimits.displayText(metadata.string("description").orEmpty(), WcLimits.MAX_DESCRIPTION_LENGTH),
            url = url,
            icons = icons,
            redirect = (metadata["redirect"] as? JsonObject)?.string("native")?.takeIf { it.length <= WcLimits.MAX_URL_LENGTH }
        )
    }

    /** Keep chain keys distinct. Merging their method lists here would grant each chain the others' methods. */
    fun proposalNamespaces(element: JsonElement?): Map<String, WcStoredProposalNamespace> {
        if (element == null || element is JsonNull) return emptyMap()
        val namespaces = element as? JsonObject ?: invalid("Malformed namespaces")
        if (namespaces.size > WcLimits.MAX_NAMESPACES) refuse(WcErrors.LIMIT_EXCEEDED, "Too many namespaces")
        val parsed = namespaces.mapValues { (key, value) -> proposalNamespace(key, value) }
        val byFamily = parsed.values.flatMap { it.chains.orEmpty() }.distinct().groupBy { it.substringBefore(':') }
        if (byFamily.values.any { it.size > WcLimits.MAX_CHAINS_PER_NAMESPACE }) {
            refuse(WcErrors.LIMIT_EXCEEDED, "Too many chains")
        }
        return parsed
    }

    private fun proposalNamespace(key: String, value: JsonElement): WcStoredProposalNamespace {
        val namespace = value as? JsonObject ?: invalid("Malformed namespace")
        val isChainKey = key.contains(':')
        val isValidKey = if (isChainKey) WcLimits.isCaip2(key) else WcLimits.isNamespaceKey(key)
        if (!isValidKey) refuse(WcErrors.UNSUPPORTED_NAMESPACE_KEY, "Unsupported namespace key.")
        val namespaceKey = key.substringBefore(':')
        val chains = if (isChainKey) {
            if ("chains" in namespace && namespace["chains"].stringList(1) != listOf(key)) {
                refuse(WcErrors.UNSUPPORTED_CHAINS, "Conflicting chain key and list.")
            }
            listOf(key)
        } else {
            namespace["chains"].stringList(WcLimits.MAX_CHAINS_PER_NAMESPACE) ?: refuse(WcErrors.UNSUPPORTED_CHAINS, "Unsupported chains.")
        }
        if (chains.any { !WcLimits.isCaip2(it) || it.substringBefore(':') != namespaceKey }) {
            refuse(WcErrors.UNSUPPORTED_CHAINS, "Unsupported chains.")
        }
        val methods = names(namespace["methods"], WcLimits.MAX_METHODS_PER_NAMESPACE, WcErrors.UNSUPPORTED_METHODS)
        val events = names(namespace["events"], WcLimits.MAX_EVENTS_PER_NAMESPACE, WcErrors.INVALID_EVENT)
        return WcStoredProposalNamespace(chains = chains, methods = methods, events = events)
    }

    private fun names(
        element: JsonElement?,
        maxSize: Int,
        code: Long
    ): List<String> {
        val names = element.stringList(maxSize) ?: refuse(code, "Malformed or too many names")
        if (names.any { !WcLimits.isName(it) }) refuse(code, "Malformed name")
        return names.distinct()
    }

    /** Session namespaces as `wc_sessionSettle` and `wc_sessionUpdate` send them. */
    fun sessionNamespacesJson(namespaces: Map<String, WcStoredSessionNamespace>): JsonObject = buildJsonObject {
        namespaces.forEach { (key, namespace) ->
            put(
                key,
                buildJsonObject {
                    namespace.chains?.let { chains -> put("chains", strings(chains)) }
                    put("accounts", strings(namespace.accounts))
                    put("methods", strings(namespace.methods))
                    put("events", strings(namespace.events))
                }
            )
        }
    }

    private fun strings(values: List<String>) = buildJsonArray { values.forEach { add(JsonPrimitive(it)) } }

    private fun scopesFor(
        chain: String,
        required: Map<String, WcStoredProposalNamespace>,
        optional: Map<String, WcStoredProposalNamespace>
    ): List<WcStoredProposalNamespace> {
        val family = chain.substringBefore(':')
        return listOfNotNull(
            required[family]?.takeIf { chain in it.chains.orEmpty() },
            optional[family]?.takeIf { chain in it.chains.orEmpty() },
            required[chain]?.takeIf { it.chains == null || it.chains == listOf(chain) },
            optional[chain]?.takeIf { it.chains == null || it.chains == listOf(chain) }
        )
    }

    /** Check approval and updates against the original methods on every chain in each grant. */
    fun checkApproval(proposal: WcStoredProposal, namespaces: Map<String, WcStoredSessionNamespace>) {
        if (namespaces.isEmpty()) refuse(WcErrors.UNSUPPORTED_ACCOUNTS, "No accounts approved")
        for ((key, namespace) in namespaces) {
            val chains = namespace.chains.orEmpty()
            for (chain in chains) {
                if (key != chain && key != chain.substringBefore(':')) {
                    refuse(WcErrors.UNSUPPORTED_NAMESPACE_KEY, "Unsupported namespace key.")
                }
                val asked = scopesFor(chain, proposal.requiredNamespaces, proposal.optionalNamespaces)
                if (asked.isEmpty()) refuse(WcErrors.UNSUPPORTED_CHAINS, "Unsupported chains.")
                if (namespace.methods.any { method -> asked.none { method in it.methods } }) {
                    refuse(WcErrors.UNSUPPORTED_METHODS, "Unsupported methods.")
                }
                if (namespace.events.any { event -> asked.none { event in it.events } }) {
                    refuse(WcErrors.INVALID_EVENT, "Unsupported events.")
                }
            }
            val accountsValid = namespace.accounts.isNotEmpty() &&
                namespace.accounts.all { WcLimits.isCaip10(it) && it.substringBeforeLast(':') in chains }
            if (!accountsValid) refuse(WcErrors.UNSUPPORTED_ACCOUNTS, "Unsupported accounts.")
        }
    }

    /**
     * Check the whole stored topic before exposing any method. Legacy family entries may be the
     * union of unrelated chain keys. A new settlement can group chains, but every method still
     * needs evidence on every chain. Never turn an ambiguous record into a trusted subset.
     */
    fun requiresReconnect(session: WcStoredSession): Boolean {
        val required = session.requiredNamespaces ?: return true
        val optional = session.optionalNamespaces ?: return true
        if (session.namespaces.isEmpty()) return true
        for ((key, scope) in required.entries + optional.entries) {
            val chains = scope.chains ?: listOf(key)
            if (chains.isEmpty() || (!session.scopedPermissions && chains.distinct().size > 1)) return true
            if (chains.any { !WcLimits.isCaip2(it) || (key != it && key != it.substringBefore(':')) }) return true
            if (scope.methods.any { !WcLimits.isName(it) }) return true
        }
        val seen = mutableSetOf<String>()
        for ((key, grant) in session.namespaces) {
            val chains = approvedChains(grant)
            if (grant.accounts.isEmpty() || grant.accounts.any { !WcLimits.isCaip10(it) }) return true
            if (!session.scopedPermissions && chains.size > 1) return true
            for (chain in chains) {
                if (!seen.add(chain) || (key != chain && key != chain.substringBefore(':'))) return true
                if (grant.chains?.contains(chain) == false || grant.accounts.none { it.startsWith("$chain:") }) return true
                val scopes = scopesFor(chain, required, optional)
                if (scopes.isEmpty() || grant.methods.any { method -> scopes.none { method in it.methods } }) return true
                if (!session.scopedPermissions && scopes.none { it.methods.containsAll(grant.methods) }) return true
            }
        }
        return false
    }

    fun permits(session: WcStoredSession, chain: String, method: String): Boolean {
        if (requiresReconnect(session)) return false
        val grant = session.namespaces[chain] ?: session.namespaces[chain.substringBefore(':')] ?: return false
        return method in grant.methods && grant.accounts.any { it.startsWith("$chain:") }
    }

    /** The chains a session approved in the namespace of [chainId]: its chains and its accounts' chains. */
    fun approvedChains(namespace: WcStoredSessionNamespace): Set<String> =
        namespace.chains.orEmpty().toSet() + namespace.accounts.map { it.substringBeforeLast(':') }

    private fun invalid(message: String): Nothing = refuse(WcErrors.INVALID_REQUEST, message)
}

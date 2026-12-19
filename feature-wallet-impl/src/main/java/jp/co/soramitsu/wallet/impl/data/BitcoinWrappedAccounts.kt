package jp.co.soramitsu.wallet.impl.data

import jp.co.soramitsu.common.data.network.send.WalletSendJournal
import jp.co.soramitsu.common.data.storage.Preferences
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Public discovery consent only. Every scan and send must still prove ownership of the primary address. */
@Singleton
class BitcoinWrappedAccounts @Inject constructor(private val preferences: Preferences) {
    data class Selection internal constructor(internal val field: String, val revision: String?) {
        val enabled: Boolean get() = revision?.startsWith("on/") == true
    }

    @Synchronized
    fun read(metaId: Long, chainId: String, primary: String): Selection {
        require(chainId.isNotBlank() && primary.isNotBlank())
        val scope = "$metaId:" + chainId.length + ":$chainId:" + primary.lowercase()
        val field = "bitcoin.bip49." + WalletSendJournal.scopeHash(scope)
        return Selection(field, preferences.getString(field)?.also {
            val id = it.substringAfter('/')
            check(it.substringBefore('/') in setOf("on", "off") && UUID.fromString(id).toString() == id)
        })
    }

    @Synchronized
    fun requireCurrent(selection: Selection) {
        check(preferences.getString(selection.field) == selection.revision) { "Bitcoin discovery changed" }
    }

    /** Use fresh revisions even when reverting to native-only, so old quotes cannot revive. */
    @Synchronized
    fun toggle(selection: Selection) {
        requireCurrent(selection)
        val next = (if (selection.enabled) "off/" else "on/") + UUID.randomUUID()
        if (!preferences.replaceStringsDurably(mapOf(selection.field to next), emptySet())) {
            // SharedPreferences may publish the new value in memory even on a failed disk write.
            preferences.putString(selection.field, selection.revision)
            error("Could not save Bitcoin discovery setting")
        }
    }
}

@file:Suppress("PackageNaming") // Preserve the existing runtime multiNetwork package.

package jp.co.soramitsu.runtime.multiNetwork.chain

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A failed catalog refresh can retain old entries, including historical database migration rows. */
internal fun isRetiredCatalogEndpoint(url: String?): Boolean {
    val host = url?.toHttpUrlOrNull()?.host?.trimEnd('.') ?: return false
    return host == "tachi.soramitsu.co.jp" ||
        host.endsWith(".tachi.soramitsu.co.jp") ||
        host == "fearless-ton-bridge.odachi.soramitsu.co.jp"
}

package jp.co.soramitsu.wallet.impl.data.network.blockchain

import io.mockk.mockk
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.core.extrinsic.ExtrinsicService
import jp.co.soramitsu.testshared.submission.ExtrinsicNode
import jp.co.soramitsu.testshared.submission.walletExtrinsicService
import jp.co.soramitsu.wallet.impl.data.repository.CrossChainSubmissionJournal

/** How the retry tests build the app's submission path; with [retryTestSubstrateSource] all that differs in a770b6a00. */
internal fun retryTestExtrinsicService(node: ExtrinsicNode, preferences: Preferences): ExtrinsicService =
    walletExtrinsicService(node, preferences, CrossChainSubmissionJournal(preferences))

/** The transfers of the wallet [walletId], whose app keeps its records in [preferences]. */
internal fun retryTestSubstrateSource(node: ExtrinsicNode, preferences: Preferences, walletId: Long = 1L): WssSubstrateSource {
    val extrinsicService = retryTestExtrinsicService(node, preferences)
    return WssSubstrateSource(mockk(), mockk(), extrinsicService, GatedSubstrateTransfers(extrinsicService) { _, _ -> walletId })
}

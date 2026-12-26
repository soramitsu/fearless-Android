package jp.co.soramitsu.wallet.impl.presentation.send

import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.submission.ShownSubmissions
import jp.co.soramitsu.common.submission.unverifiedMessage
import jp.co.soramitsu.feature_wallet_impl.R
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EvmSendJournal

internal fun ResourceManager.evmStatusMessage(status: EvmSendJournal.Status, hash: String): String = when (status) {
    EvmSendJournal.Status.Unknown -> getString(R.string.signing_transaction_unconfirmed, hash)
    EvmSendJournal.Status.Pending -> getString(R.string.transaction_status_pending) + "\n" + hash
    EvmSendJournal.Status.Confirmed -> ShownSubmissions.message(hash, getString(R.string.send_confirmed_message) + "\n" + hash)
    EvmSendJournal.Status.Unverified -> unverifiedMessage(hash)
    EvmSendJournal.Status.Replaced -> getString(R.string.send_evm_replaced) + "\n" + hash
    EvmSendJournal.Status.Failed -> getString(R.string.send_failed_message) + "\n" + hash
}

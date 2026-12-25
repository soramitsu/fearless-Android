package jp.co.soramitsu.common.wallet

import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.utils.IrohaDataModel
import org.junit.Assume.assumeTrue

/** Whether the wallet pins a Taira ledger of data model 5, whose addresses commit to a key instead of holding it. */
internal val tairaCommits: Boolean
    get() = UniversalWalletRegistry.taira.dataModel == IrohaDataModel.COMMITTED

/** Skips a test that only means something on a network pinned to data model 5. It runs again when the pin moves there. */
internal fun assumeTairaCommits() = assumeTrue("Taira is pinned to data model 4", tairaCommits)

/** The data model that this network's ledger does not have. */
internal val UniversalWalletRegistry.IrohaNetwork.otherDataModel: IrohaDataModel
    get() = if (dataModel == IrohaDataModel.COMMITTED) IrohaDataModel.KEYED else IrohaDataModel.COMMITTED

/** The shared wallet vectors. The `-model5` files have the same words and Taira's accounts in data model 5. */
internal fun walletVectorFile(name: String, taira: IrohaDataModel = UniversalWalletRegistry.taira.dataModel): String =
    if (taira == IrohaDataModel.COMMITTED) "$name-model5.json" else "$name.json"

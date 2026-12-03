package jp.co.soramitsu.onboarding.impl

import jp.co.soramitsu.account.api.domain.model.AccountType
import jp.co.soramitsu.account.api.domain.model.ImportMode
import jp.co.soramitsu.common.model.WalletEcosystem
import kotlinx.coroutines.flow.Flow

interface OnboardingRouter {

    fun openCreateAccountFromOnboarding(accountType: AccountType)

    fun backToWelcomeScreen()

    fun openImportAccountScreen(walletEcosystem: WalletEcosystem, importMode: ImportMode)

    fun openImportRemoteWalletDialog()

    fun back()

    fun backWithResult(vararg results: Pair<String, Any?>)

    fun openSelectImportModeForResult(): Flow<ImportMode>

    fun openCreatePincode()

    fun openInitialCheckPincode()

    /** Saved endpoint recovery is reachable without a selected wallet. */
    fun openSavedEndpoints()

    fun openWalletFileExport(walletId: Long, onboarding: Boolean, createPin: Boolean)

    fun openWalletFileRestore(onboarding: Boolean, hasPin: Boolean)

    fun openMain()
}

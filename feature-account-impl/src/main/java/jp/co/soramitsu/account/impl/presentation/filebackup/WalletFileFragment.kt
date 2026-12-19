package jp.co.soramitsu.account.impl.presentation.filebackup

import android.os.Bundle
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.ModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.os.bundleOf
import androidx.fragment.app.viewModels
import dagger.hilt.android.AndroidEntryPoint
import jp.co.soramitsu.account.impl.presentation.common.SecureScreenGuard
import jp.co.soramitsu.backup.file.WalletBackupNfc
import jp.co.soramitsu.common.base.BaseComposeFragment

@AndroidEntryPoint
class WalletFileFragment : BaseComposeFragment<WalletFileViewModel>() {
    override val secureSurface = true
    override val viewModel: WalletFileViewModel by viewModels()
    private val secureScreen = SecureScreenGuard(this, warnAboutScreenReaders = true)
    private var nfcAvailable by mutableStateOf(false)
    private val choose = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(viewModel::readFile) }
    private val confirmCopy = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(viewModel::confirmOffDeviceCopy) }
    private val create = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri -> uri?.let(viewModel::save) }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        secureScreen.onViewCreated()
        super.onViewCreated(view, savedInstanceState)
    }

    override fun onStart() {
        super.onStart()
        secureScreen.onStart()
    }

    override fun onResume() {
        super.onResume()
        nfcAvailable = WalletBackupNfc.isAvailable(requireContext())
    }

    override fun onStop() {
        secureScreen.onStop()
        super.onStop()
    }

    override fun onDestroyView() {
        secureScreen.onDestroyView()
        super.onDestroyView()
    }

    @OptIn(ExperimentalMaterialApi::class)
    @Composable
    override fun Content(padding: PaddingValues, scrollState: ScrollState, modalBottomSheetState: ModalBottomSheetState) {
        BackHandler { if (viewModel.scanning) viewModel.cancelScan() else viewModel.finish() }
        WalletFileScreen(viewModel, scrollState, nfcAvailable,
            choose = { choose.launch(arrayOf("*/*")) },
            save = { create.launch("Fearless-wallet.fearlessbackup") },
            confirmCopy = { confirmCopy.launch(arrayOf("*/*")) },
            scan = { pin, setup -> viewModel.scan(requireActivity(), pin, setup) })
    }

    companion object {
        internal const val WALLET_ID = "fileBackupWalletId"
        internal const val ONBOARDING = "fileBackupOnboarding"
        fun args(walletId: Long?, onboarding: Boolean): Bundle = bundleOf(ONBOARDING to onboarding).apply {
            if (walletId != null) putLong(WALLET_ID, walletId)
        }
    }
}

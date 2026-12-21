package jp.co.soramitsu.common.base

import android.annotation.SuppressLint
import android.graphics.Rect
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.lifecycle.LiveData
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import jp.co.soramitsu.common.R
import jp.co.soramitsu.common.compose.component.emptyClick
import androidx.compose.runtime.CompositionLocalProvider
import jp.co.soramitsu.common.compose.theme.FearlessTheme
import jp.co.soramitsu.common.compose.theme.fw.LocalFwSecureSurface
import jp.co.soramitsu.common.compose.theme.fw.fwSheetNavigationBar
import jp.co.soramitsu.common.presentation.ErrorDialog
import jp.co.soramitsu.common.submission.messageObserver
import jp.co.soramitsu.common.utils.Event
import jp.co.soramitsu.common.utils.EventObserver

abstract class BaseComposeBottomSheetDialogFragment<T : BaseViewModel> : BottomSheetDialogFragment() {

    abstract val viewModel: T

    /** Shared sheets include signing and recovery routes: only press feedback is allowed by default. */
    protected open val secureSurface: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NO_TITLE, R.style.CustomBottomSheetDialogTheme)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @SuppressLint("UnusedMaterialScaffoldPaddingParameter")
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        setupBottomSheet()
        return ComposeView(requireContext()).apply {
            setContent {
                FearlessTheme {
                    CompositionLocalProvider(LocalFwSecureSurface provides secureSurface) {
                        Box(
                            modifier = Modifier
                                .semantics {
                                    testTagsAsResourceId = true
                                }
                        ) {
                            Content(PaddingValues())
                        }
                    }
                }
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewModel.messageLiveData.observe(viewLifecycleOwner, messageObserver(viewLifecycleOwner.lifecycle, ::showMessage))
        viewModel.errorLiveData.observeEvent {
            showErrorDialog(resources.getString(R.string.common_error_general_title), it)
        }
        viewModel.errorWithTitleLiveData.observeEvent { (title, message) ->
            showErrorDialog(title, message)
        }
        viewModel.errorDialogStateLiveData.observeEvent { errorDialogState ->
            showErrorDialog(
                title = errorDialogState.title,
                message = errorDialogState.message,
                buttonsOrientation = errorDialogState.buttonsOrientation,
                positiveButtonText = errorDialogState.positiveButtonText,
                negativeButtonText = errorDialogState.negativeButtonText,
                positiveClick = errorDialogState.positiveClick,
                negativeClick = errorDialogState.negativeClick,
                onBackClick = errorDialogState.onBackClick,
                isHideable = errorDialogState.isHideable
            )
        }
        view.viewTreeObserver.addOnGlobalLayoutListener {
            val r = Rect()
            // r will be populated with the coordinates of your view that area still visible.
            view.getWindowVisibleDisplayFrame(r)
            val heightDiff: Int = view.rootView.height - (r.bottom - r.top)

            // if more than 100 pixels, its probably a keyboard...
            viewModel.isSoftKeyboardOpenFlow.value = heightDiff > 500
        }
    }

    protected fun showErrorDialog(
        title: String? = null,
        message: String,
        positiveButtonText: String? = requireContext().resources.getString(R.string.common_ok),
        negativeButtonText: String? = null,
        buttonsOrientation: Int = LinearLayout.VERTICAL,
        positiveClick: () -> Unit = emptyClick,
        negativeClick: () -> Unit = emptyClick,
        onBackClick: () -> Unit = emptyClick,
        isHideable: Boolean = true
    ) {
        ErrorDialog(
            title = title,
            message = message,
            buttonsOrientation = buttonsOrientation,
            positiveButtonText = positiveButtonText,
            negativeButtonText = negativeButtonText,
            positiveClick = positiveClick,
            negativeClick = negativeClick,
            onBackClick = onBackClick,
            isHideable = isHideable
        ).show(childFragmentManager)
    }

    protected fun showMessage(text: String) {
        Toast.makeText(requireContext(), text, Toast.LENGTH_SHORT)
            .show()
    }

    @Composable
    abstract fun Content(padding: PaddingValues)

    @Composable
    open fun Toolbar() = Unit

    fun <V> LiveData<V>.observe(observer: (V) -> Unit) {
        observe(viewLifecycleOwner, observer)
    }

    inline fun <V> LiveData<Event<V>>.observeEvent(crossinline observer: (V) -> Unit) {
        observe(
            viewLifecycleOwner,
            EventObserver {
                observer.invoke(it)
            }
        )
    }

    private fun setupBottomSheet() {
        dialog?.setOnShowListener {
            val bottomSheetDialog = it as BottomSheetDialog
            bottomSheetDialog.fwSheetNavigationBar()
            setupBehavior(bottomSheetDialog.behavior)
        }
    }

    /**
     * From Android 13 Material answers system Back on a sheet: it hides a hideable one, which cancels the dialog, and
     * can only collapse any other. Before Android 13 Back cancels the dialog. A sheet whose Back does something else
     * puts a `BackHandler` in [Content]: composition runs after the dialog attaches, so it runs ahead of Material's.
     * The activity's dispatcher and `Dialog.onBackPressed` never see Back here.
     */
    protected open fun setupBehavior(behavior: BottomSheetBehavior<FrameLayout>) {
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        behavior.isDraggable = false
        behavior.isHideable = true
    }
}

package jp.co.soramitsu.common.base

import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.LayerDrawable
import androidx.core.content.ContextCompat
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.Fragment
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.lifecycleScope
import jp.co.soramitsu.common.R
import jp.co.soramitsu.common.compose.theme.fw.FwRestyle
import jp.co.soramitsu.common.presentation.ErrorDialog
import jp.co.soramitsu.common.submission.messageObserver
import jp.co.soramitsu.common.utils.Event
import jp.co.soramitsu.common.utils.EventCollector
import jp.co.soramitsu.common.utils.EventObserver
import jp.co.soramitsu.common.utils.bindTo
import jp.co.soramitsu.common.utils.dp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.launch

abstract class BaseFragment<T : BaseViewModel> : Fragment {

    abstract val viewModel: T

    constructor(contentLayoutId: Int) : super(contentLayoutId)

    constructor() : super()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // The legacy page image was darkened with a tint; the sun-lit page is already its final light.
        // Plain black page roots of XML screens get the same page light.
        if (FwRestyle.paletteEnabled) {
            val background = view.background
            if (background is ColorDrawable && background.color == android.graphics.Color.BLACK) {
                view.background = ContextCompat.getDrawable(view.context, R.drawable.fw_page_sunlit)
            }
            if (view.background is LayerDrawable) view.backgroundTintList = null
        }

        initViews()
        subscribe(viewModel)

        viewModel.errorLiveData.observeEvent(::showError)

        viewModel.errorWithTitleLiveData.observeEvent {
            showErrorWithTitle(it.first, it.second)
        }

        viewModel.messageLiveData.observe(viewLifecycleOwner, messageObserver(viewLifecycleOwner.lifecycle, ::showMessage))

        viewModel.errorDialogStateLiveData.observeEvent { errorDialogState ->
            ErrorDialog(
                title = errorDialogState.title,
                message = errorDialogState.message,
                positiveButtonText = errorDialogState.positiveButtonText,
                negativeButtonText = errorDialogState.negativeButtonText,
                positiveClick = errorDialogState.positiveClick,
                negativeClick = errorDialogState.negativeClick,
                onBackClick = errorDialogState.onBackClick,
                buttonsOrientation = errorDialogState.buttonsOrientation,
                isHideable = errorDialogState.isHideable
            ).show(childFragmentManager)
        }
    }

    protected inline fun onBackPressed(crossinline action: () -> Unit) {
        val callback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                action()
            }
        }

        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, callback)
    }

    protected fun showError(errorMessage: String) {
        buildErrorDialog(getString(R.string.common_error_general_title), errorMessage)
            .show(childFragmentManager)
    }

    private fun showErrorWithTitle(title: String, errorMessage: String) {
        buildErrorDialog(title, errorMessage).show(childFragmentManager)
    }

    protected open fun buildErrorDialog(title: String, errorMessage: String): ErrorDialog {
        val buttonText = requireContext().resources.getString(R.string.common_ok)
        return ErrorDialog(title = title, message = errorMessage, positiveButtonText = buttonText)
    }

    protected fun showMessage(text: String) {
        Toast.makeText(requireContext(), text, Toast.LENGTH_SHORT)
            .show()
    }

    inline fun <V> LiveData<Event<V>>.observeEvent(crossinline observer: (V) -> Unit) {
        observe(
            viewLifecycleOwner,
            EventObserver {
                observer.invoke(it)
            }
        )
    }

    inline fun <V> Flow<Event<V>>.collectEvent(crossinline observer: (V) -> Unit) {
        lifecycleScope.launch {
            collect(
                EventCollector {
                    observer.invoke(it)
                }
            )
        }
    }

    inline fun <V> Flow<V>.observe(noinline collector: suspend (V) -> Unit) {
        lifecycleScope.launchWhenResumed {
            collect(FlowCollector(collector))
        }
    }

    fun <V> LiveData<V>.observe(observer: (V) -> Unit) {
        observe(viewLifecycleOwner, observer)
    }

    inline fun <reified T : ViewState> LiveData<ViewState>.observeState(crossinline observer: (T) -> Unit) {
        observe(viewLifecycleOwner) {
            if (it is T) {
                observer(it)
            }
        }
    }

    val Int.dp: Int
        get() = dp(requireContext())

    protected fun EditText.bindTo(liveData: MutableLiveData<String>) = bindTo(liveData, viewLifecycleOwner)

    protected inline fun <reified T> argument(key: String): T = requireArguments()[key] as T

    abstract fun initViews()

    abstract fun subscribe(viewModel: T)
}

interface ViewState {
    object Empty : ViewState
}

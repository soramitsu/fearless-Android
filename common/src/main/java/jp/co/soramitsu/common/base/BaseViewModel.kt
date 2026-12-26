package jp.co.soramitsu.common.base

import android.widget.LinearLayout
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import jp.co.soramitsu.common.base.errors.TitledException
import jp.co.soramitsu.common.base.errors.ValidationException
import jp.co.soramitsu.common.base.models.ErrorDialogState
import jp.co.soramitsu.common.compose.component.emptyClick
import jp.co.soramitsu.common.submission.SubmissionMessage
import jp.co.soramitsu.common.utils.Event
import jp.co.soramitsu.common.utils.asLiveData
import jp.co.soramitsu.common.validation.ProgressConsumer
import jp.co.soramitsu.common.validation.ValidationExecutor
import jp.co.soramitsu.common.validation.ValidationSystem
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.shareIn

typealias TitleAndMessage = Pair<String, String>

open class BaseViewModel : ViewModel(), CoroutineScope {

    private val _errorLiveData = MutableLiveData<Event<String>>()
    val errorLiveData: LiveData<Event<String>> = _errorLiveData

    private val _errorWithTitleLiveData = MutableLiveData<Event<TitleAndMessage>>()
    val errorWithTitleLiveData: LiveData<Event<TitleAndMessage>> = _errorWithTitleLiveData

    private val _errorDialogStateLiveData = MutableLiveData<Event<ErrorDialogState>>()
    val errorDialogStateLiveData: LiveData<Event<ErrorDialogState>> = _errorDialogStateLiveData

    private val _messageLiveData = MutableLiveData<Event<String>>()
    val messageLiveData: LiveData<Event<String>> = _messageLiveData

    open val isSoftKeyboardOpenFlow: MutableStateFlow<Boolean> = MutableStateFlow(false)

    fun showMessage(text: String) {
        _messageLiveData.value = Event(text)
    }

    /** Says that [transactionHash] was sent with a [text] that does not name it. */
    fun showMessage(text: String, transactionHash: String) {
        _messageLiveData.value = SubmissionMessage(text, transactionHash)
    }

    fun showError(title: String, text: String) {
        _errorWithTitleLiveData.value = Event(title to text)
    }

    fun showError(text: String) {
        _errorLiveData.value = Event(text)
    }

    fun showError(
        title: String? = null,
        message: String,
        positiveButtonText: String? = null,
        negativeButtonText: String? = null,
        buttonsOrientation: Int = LinearLayout.VERTICAL,
        positiveClick: () -> Unit = emptyClick,
        negativeClick: () -> Unit = emptyClick,
        onBackClick: () -> Unit = emptyClick,
        isHideable: Boolean = true
    ) {
        _errorDialogStateLiveData.value = Event(
            ErrorDialogState(
                title = title,
                message = message,
                positiveButtonText = positiveButtonText,
                negativeButtonText = negativeButtonText,
                buttonsOrientation = buttonsOrientation,
                positiveClick = positiveClick,
                negativeClick = negativeClick,
                onBackClick = onBackClick,
                isHideable = isHideable
            )
        )
    }

    open fun showError(throwable: Throwable) {
        when (throwable) {
            is ValidationException -> {
                val (title, text) = throwable
                _errorWithTitleLiveData.value = Event(title to text)
            }

            is TitledException -> {
                _errorWithTitleLiveData.value = Event(throwable.title to throwable.message.orEmpty())
            }

            else -> {
                throwable.message?.let(this::showError)
            }
        }
    }

    override val coroutineContext: CoroutineContext
        get() = viewModelScope.coroutineContext

    fun <T> Flow<T>.asLiveData(): LiveData<T> {
        return asLiveData(viewModelScope)
    }

    fun <T> Flow<T>.share() = shareIn(viewModelScope, started = SharingStarted.Eagerly, replay = 1)

    suspend fun <P, S> ValidationExecutor.requireValid(
        validationSystem: ValidationSystem<P, S>,
        payload: P,
        validationFailureTransformer: (S) -> TitleAndMessage,
        progressConsumer: ProgressConsumer? = null,
        autoFixPayload: (original: P, failureStatus: S) -> P = { original, _ -> original },
        block: (P) -> Unit
    ) = requireValid(
        validationSystem = validationSystem,
        payload = payload,
        errorDisplayer = ::showError,
        validationFailureTransformer = validationFailureTransformer,
        progressConsumer = progressConsumer,
        autoFixPayload = autoFixPayload,
        block = block
    )
}

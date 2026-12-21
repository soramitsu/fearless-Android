package jp.co.soramitsu.common.submission

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.withResumed

/**
 * This screen says what became of [transactionHash]: reported to [ShownSubmissions] once the screen is resumed. Null
 * while its outcome is unknown.
 */
@Composable
fun OutcomeOnScreen(transactionHash: String?) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(transactionHash) {
        if (transactionHash != null) lifecycle.withResumed { ShownSubmissions.outcomeShown(transactionHash) }
    }
}

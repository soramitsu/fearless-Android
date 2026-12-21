package jp.co.soramitsu.tonconnect.impl.presentation.dappscreen

import jp.co.soramitsu.tonconnect.api.model.BridgeError
import org.json.JSONObject

data class FunctionResponseBridgeMessage(
    val invocationId: String,
    val status: String,
    val data: Any
) : BridgeMessage(Type.FunctionResponse) {

    constructor(invocationId: String, error: Throwable) : this(
        invocationId = invocationId,
        status = "rejected",
        data = pageErrorText(error)
    )

    override fun createJSON(): JSONObject {
        val json = JSONObject()
        json.put("type", type.value)
        json.put("invocationId", invocationId)
        json.put("status", status)
        json.put("data", data)
        return json
    }
}

/**
 * What a page is told when its call failed: the TON standard's own text for a [BridgeError], one fixed text for
 * anything else. The message of another failure can name the user's node and its key, an address or a file, so it
 * never leaves the app.
 */
internal fun pageErrorText(error: Throwable): String =
    (error as? BridgeError.Exception)?.error?.message ?: UNKNOWN_CLIENT_ERROR

private const val UNKNOWN_CLIENT_ERROR = "unknown client error"

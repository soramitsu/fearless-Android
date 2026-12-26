package jp.co.soramitsu.nft.impl.navigation

sealed interface NavAction {

    object BackPressed : NavAction

    object QRCodeScanner : NavAction

    class ShowError(
        val errorTitle: String?,
        val errorText: String
    ) : NavAction

    /** A dialog whose positive button runs [onPositive]; the other button and Back only close it. */
    class ShowDialog(
        val title: String?,
        val message: String,
        val positiveText: String,
        val negativeText: String?,
        val onPositive: () -> Unit
    ) : NavAction

    @JvmInline
    value class ShowToast(
        val toastMessage: String
    ) : NavAction

    @JvmInline
    value class ShareText(
        val text: String
    ) : NavAction
}

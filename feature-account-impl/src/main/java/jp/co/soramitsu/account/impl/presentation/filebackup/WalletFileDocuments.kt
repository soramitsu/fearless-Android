package jp.co.soramitsu.account.impl.presentation.filebackup

import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import jp.co.soramitsu.backup.file.WalletBackupFile

internal object WalletFileDocuments {
    // A cloud or removable provider can still be opened from this phone. The user
    // confirms independent access when reopening the copy and we verify its exact bytes.
    fun canBeOffDevice(uri: Uri): Boolean {
        if (uri.scheme != "content") return false
        // Android may qualify a provider with the numeric profile ID (e.g. 10@authority).
        val provider = uri.authority?.substringAfterLast('@')?.lowercase()
        return when (provider) {
            null, "", "com.android.providers.downloads.documents", "com.android.providers.media.documents" -> false
            "com.android.externalstorage.documents" ->
                uri.lastPathSegment?.substringBefore(':')?.lowercase() !in setOf(null, "", "primary", "home")
            else -> true
        }
    }

    fun read(input: InputStream): ByteArray = input.use {
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = it.read(buffer)
            if (count < 0) break
            require(count > 0 && result.size() + count <= WalletBackupFile.MAX_FILE_BYTES)
            result.write(buffer, 0, count)
        }
        result.toByteArray().also { bytes -> require(bytes.isNotEmpty()) }
    }

    /** Some document providers acknowledge a write before it can be read back. */
    fun writeVerified(bytes: ByteArray, output: () -> OutputStream?, reopen: () -> InputStream?) {
        require(bytes.isNotEmpty() && bytes.size <= WalletBackupFile.MAX_FILE_BYTES)
        checkNotNull(output()).use { it.write(bytes) }
        val saved = read(checkNotNull(reopen()))
        check(MessageDigest.isEqual(bytes, saved))
    }
}

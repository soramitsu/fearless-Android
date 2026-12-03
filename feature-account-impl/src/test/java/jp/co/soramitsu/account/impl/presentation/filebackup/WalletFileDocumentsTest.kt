package jp.co.soramitsu.account.impl.presentation.filebackup

import android.net.Uri
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayOutputStream
import jp.co.soramitsu.backup.file.WalletBackupFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletFileDocumentsTest {
    @Test fun verificationDistinguishesPhoneStorageFromRemovableAndCloudCopies() {
        fun document(provider: String, id: String): Uri = mockk {
            every { scheme } returns "content"
            every { authority } returns provider
            every { lastPathSegment } returns id
        }
        for (id in listOf("primary:Download/wallet", "home:wallet")) {
            assertFalse(WalletFileDocuments.canBeOffDevice(document("com.android.externalstorage.documents", id)))
        }
        assertFalse(WalletFileDocuments.canBeOffDevice(document("com.android.providers.downloads.documents", "123")))
        assertFalse(WalletFileDocuments.canBeOffDevice(document("10@com.android.providers.downloads.documents", "123")))
        assertFalse(WalletFileDocuments.canBeOffDevice(document("10@com.android.externalstorage.documents", "primary:Download/wallet")))
        assertTrue(WalletFileDocuments.canBeOffDevice(document("com.android.externalstorage.documents", "A0B1-ABCD:wallet")))
        assertTrue(WalletFileDocuments.canBeOffDevice(document("cloud.documents", "wallet")))
    }

    @Test fun readsVerifiedFileAndRejectsShortOrOversizedProviderResults() {
        val data = ByteArray(16_384) { it.toByte() }
        val destination = ByteArrayOutputStream()
        WalletFileDocuments.writeVerified(data, { destination }, { destination.toByteArray().inputStream() })
        assertArrayEquals(data, WalletFileDocuments.read(destination.toByteArray().inputStream()))
        assertTrue(runCatching { WalletFileDocuments.writeVerified(data, { destination }, { byteArrayOf(1).inputStream() }) }.isFailure)
        assertTrue(runCatching { WalletFileDocuments.writeVerified(data, { null }, { data.inputStream() }) }.isFailure)
        assertTrue(runCatching { WalletFileDocuments.read(ByteArray(WalletBackupFile.MAX_FILE_BYTES + 1).inputStream()) }.isFailure)
    }

}

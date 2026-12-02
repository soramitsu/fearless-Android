package jp.co.soramitsu.account.impl.presentation.filebackup

import java.io.ByteArrayOutputStream
import jp.co.soramitsu.backup.file.WalletBackupFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletFileDocumentsTest {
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

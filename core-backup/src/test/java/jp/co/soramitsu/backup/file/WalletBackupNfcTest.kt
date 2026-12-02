package jp.co.soramitsu.backup.file

import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import androidx.activity.ComponentActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNfcAdapter

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class WalletBackupNfcTest {
    @Test fun pauseCancelsReaderAndUnsupportedTagEndsTheNextScan() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        try {
            shadowOf(activity.packageManager).setSystemFeature(PackageManager.FEATURE_NFC, true)
            ShadowNfcAdapter.setNfcHardwareExists(true)
            val radio = shadowOf(NfcAdapter.getDefaultAdapter(activity))
            radio.setEnabled(false)
            assertFalse(WalletBackupNfc.isAvailable(activity))
            radio.setEnabled(true)
            assertTrue(WalletBackupNfc.isAvailable(activity))
            val pending = async { WalletBackupNfc.enroll(activity, ByteArray(32), emptyList()) }
            runCurrent()
            assertTrue(radio.isInReaderMode)
            controller.pause()
            runCurrent()
            assertTrue(pending.isCancelled)
            assertFalse(radio.isInReaderMode)

            controller.resume()
            val next = async { runCatching { WalletBackupNfc.unlock(activity, ByteArray(32), listOf(byteArrayOf(1))) } }
            runCurrent()
            assertTrue(radio.isInReaderMode)
            radio.dispatchTagDiscovered(ShadowNfcAdapter.createMockTag())
            runCurrent()
            assertTrue(next.await().isFailure)
            assertFalse(radio.isInReaderMode)
        } finally {
            controller.pause().stop().destroy()
            Dispatchers.resetMain()
        }
    }
}

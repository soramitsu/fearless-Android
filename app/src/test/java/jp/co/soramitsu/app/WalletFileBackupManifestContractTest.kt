package jp.co.soramitsu.app

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import jp.co.soramitsu.common.data.backup.WalletFileBackupAvailability
import jp.co.soramitsu.common.data.backup.WalletFileBackupReleaseConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.w3c.dom.Element

/** Encrypted wallet file backups with NFC YubiKeys stay compiled but unreachable until qualified on hardware. */
class WalletFileBackupManifestContractTest {

    @Test
    fun `wallet file backup is compiled off for this release`() {
        assertFalse(WalletFileBackupReleaseConfig.WALLET_FILE_BACKUP_ENABLED)
        assertFalse(WalletFileBackupAvailability().isEnabled)
    }

    @Test
    fun `the manifest requests NFC exactly when wallet file backup is on`() {
        val manifest = parse("app/src/main/AndroidManifest.xml")
        val permissions = manifest.namedChildren("uses-permission").map { it.getAttributeNS(ANDROID, "name") }
        val features = manifest.namedChildren("uses-feature").map { it.getAttributeNS(ANDROID, "name") }

        val enabled = WalletFileBackupReleaseConfig.WALLET_FILE_BACKUP_ENABLED
        assertEquals(enabled, "android.permission.NFC" in permissions)
        assertEquals(enabled, "android.hardware.nfc" in features)
    }

    @Test
    fun `the release permission allowlist requests NFC exactly when wallet file backup is on`() {
        val verifier = File(repositoryRoot(), "scripts/verify-android-aab-identity.sh").readText()
        val allowlist = verifier.substringAfter("expected_permissions = {").substringBefore("\n}\n")
        assertEquals(WalletFileBackupReleaseConfig.WALLET_FILE_BACKUP_ENABLED, "android.permission.NFC" in allowlist)
    }

    private fun Element.namedChildren(tag: String): List<Element> {
        val nodes = childNodes
        return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }.filter { it.tagName == tag }
    }

    private fun parse(path: String): Element {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        return factory.newDocumentBuilder().parse(File(repositoryRoot(), path)).documentElement
    }

    private fun repositoryRoot(): File {
        val workingDirectory = System.getProperty("user.dir") ?: error("The test process has no working directory")
        return generateSequence(File(workingDirectory)) { it.parentFile }.firstOrNull {
            File(it, "settings.gradle").isFile && File(it, "app").isDirectory
        } ?: error("Cannot locate the Fearless Android repository root")
    }

    private companion object {
        const val ANDROID = "http://schemas.android.com/apk/res/android"
    }
}

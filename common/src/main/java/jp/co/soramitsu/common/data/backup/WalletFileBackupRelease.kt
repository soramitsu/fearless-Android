package jp.co.soramitsu.common.data.backup

import javax.inject.Inject

/**
 * Release switch for encrypted wallet file backups with NFC YubiKeys (core-backup `backup.file`).
 *
 * The feature stays compiled and unit tested, but it has not yet been qualified with physical NFC
 * keys, so every entry point stays hidden: the wallet backup screen action, the offer while creating
 * a wallet, the restore button on the welcome screen and the file screen route. Turning it on also
 * needs the NFC permission and feature declarations back in the app manifest and in the release
 * permission allowlist (scripts/verify-android-aab-identity.sh); `WalletFileBackupManifestContractTest`
 * fails until both agree.
 */
object WalletFileBackupReleaseConfig {
    const val WALLET_FILE_BACKUP_ENABLED = false
}

/** Injectable view of [WalletFileBackupReleaseConfig]. Tests construct it with an explicit value. */
class WalletFileBackupAvailability(val isEnabled: Boolean) {
    @Inject
    constructor() : this(WalletFileBackupReleaseConfig.WALLET_FILE_BACKUP_ENABLED)
}

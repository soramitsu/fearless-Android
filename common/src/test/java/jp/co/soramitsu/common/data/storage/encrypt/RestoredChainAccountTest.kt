package jp.co.soramitsu.common.data.storage.encrypt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoredChainAccountTest {
    @Test fun journalRoundTripsAChainWithAnIndependentSignerAndRejectsMalformedIdentity() {
        val row = RestoredChainAccount("chain", "01".repeat(32), "02".repeat(32), "ED25519", "日 • Test", true)
        assertEquals(row, RestoredChainAccount.decode(row.encode()))
        assertEquals("313:${row.accountId}:ACCESS_SECRETS", row.secretKey(313))
        assertTrue(runCatching { RestoredChainAccount.decode(row.encode() + "[]") }.isFailure)
        assertTrue(runCatching { row.copy(accountId = "xx".repeat(32)) }.isFailure)
        assertTrue(runCatching { row.copy(cryptoType = "NONE") }.isFailure)
    }
}

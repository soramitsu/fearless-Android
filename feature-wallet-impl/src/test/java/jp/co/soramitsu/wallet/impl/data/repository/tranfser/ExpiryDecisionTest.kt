package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import org.junit.Assert.assertEquals
import org.junit.Test

class ExpiryDecisionTest {
    @Test
    fun `an expiry releases a payment only when two hosts proved it in time, or when none can prove it any more`() {
        assertEquals(ExpiryDecision.RELEASE_EXPIRED, decideExpiry(verifiable = true, corroborated = true))
        assertEquals(ExpiryDecision.KEEP_PENDING, decideExpiry(verifiable = true, corroborated = false))
        assertEquals(ExpiryDecision.RELEASE_UNVERIFIED, decideExpiry(verifiable = false, corroborated = true))
        assertEquals(ExpiryDecision.RELEASE_UNVERIFIED, decideExpiry(verifiable = false, corroborated = false))
    }
}

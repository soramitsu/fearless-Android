package jp.co.soramitsu.common.utils

import org.junit.Assert.assertEquals
import org.junit.Test
import org.ton.cell.CellBuilder

class TonTransferParamsTest {
    @Test
    fun `every message has its own expiry, the first one of a wallet too`() {
        for (seqno in listOf(0, 1, 41)) {
            val cell = CellBuilder.createCell { putTransferParams(seqno, 1_700_000_150L) }
            val slice = cell.beginParse()

            assertEquals(64, cell.bits.size)
            assertEquals(1_700_000_150L, slice.loadUInt(32).toLong())
            assertEquals(seqno, slice.loadUInt(32).toInt())
        }
    }
}

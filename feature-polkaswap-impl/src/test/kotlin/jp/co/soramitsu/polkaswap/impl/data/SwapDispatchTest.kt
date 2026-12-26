package jp.co.soramitsu.polkaswap.impl.data

import java.io.File
import java.util.zip.GZIPInputStream
import jp.co.soramitsu.core.rpc.FinalizedExtrinsicReader.DispatchEvents
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SwapDispatchTest {
    @Test fun onlyOneSystemResultAtTheExactExtrinsicIndexIsConclusive() {
        val mixed = dispatch("08" + SUCCESS + FAILED)
        assertEquals(SwapOutcome.DISPATCH_SUCCEEDED, mixed.swapDispatch(0))
        assertEquals(SwapOutcome.DISPATCH_FAILED, mixed.swapDispatch(1))
        assertEquals(SwapOutcome.INCLUDED, mixed.swapDispatch(2))
        assertEquals(SwapOutcome.INCLUDED, dispatch("00").swapDispatch(0))
        assertEquals(SwapOutcome.INCLUDED, dispatch("04" + "0000000000000200").swapDispatch(0)) // System.CodeUpdated
        assertEquals(SwapOutcome.INCLUDED, dispatch("04" + "01" + SUCCESS.drop(10)).swapDispatch(0)) // Finalization
        assertEquals(SwapOutcome.INCLUDED, dispatch("08" + SUCCESS + SUCCESS).swapDispatch(0))
        assertEquals(SwapOutcome.INCLUDED, dispatch("08" + SUCCESS + FAILED.replaceFirst("0001", "0000")).swapDispatch(0))
    }

    @Test fun truncatedNoncanonicalOrPartiallyDecodableStateIsRejected() {
        for (body in listOf("04" + SUCCESS.dropLast(2), "04" + SUCCESS + "00", "08" + SUCCESS + "ff", "0500" + SUCCESS)) {
            assertTrue(runCatching { dispatch(body).swapDispatch(0) }.isFailure)
        }
        assertTrue(runCatching { DispatchEvents("0x6d657461ff", "0x04" + SUCCESS).swapDispatch(0) }.isFailure)
    }

    companion object {
        // SCALE System.Events on SORA. ApplyExtrinsic(0) succeeded and ApplyExtrinsic(1) failed with Other.
        private const val INFO = "22e8b26256170100020000"
        const val SUCCESS = "00000000000000" + INFO
        const val FAILED = "0001000000000100" + INFO

        private val metadata by lazy {
            val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }
                .first { File(it, "settings.gradle").isFile }
            File(root, "feature-wallet-impl/src/test/resources/prod-parity/runtime/sora.json.gz")
                .inputStream().let(::GZIPInputStream).use {
                    Json.parseToJsonElement(it.readBytes().decodeToString()).jsonObject.getValue("metadata").jsonPrimitive.content
                }
        }

        fun dispatch(body: String) = DispatchEvents(metadata, "0x" + body)
    }
}

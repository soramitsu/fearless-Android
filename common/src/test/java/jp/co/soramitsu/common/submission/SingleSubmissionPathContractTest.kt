package jp.co.soramitsu.common.submission

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/** Every extrinsic of the app goes through ExtrinsicService and its gate; a second path to the node would not be held. */
class SingleSubmissionPathContractTest {
    private val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "settings.gradle").isFile || File(it, "settings.gradle.kts").isFile }

    @Test
    fun `only RpcCalls writes an extrinsic to a node`() {
        assertEquals(
            setOf("core-api/$CORE/rpc/RpcCalls.kt", "runtime-utils/$REQUESTS/SubmitExtrinsicRequest.kt"),
            sourcesWith("author_submit", "SubmitExtrinsicRequest", "SubmitAndWatchExtrinsicRequest")
        )
    }

    @Test
    fun `only ExtrinsicService calls it, inside the gate`() {
        assertEquals(
            setOf(
                "core-api/$CORE/extrinsic/ExtrinsicService.kt",
                "core-api/$CORE/rpc/RpcCalls.kt",
                "core-api/$CORE/rpc/UngatedSubmission.kt"
            ),
            sourcesWith("UngatedSubmission")
        )
        val service = File(root, "core-api/$CORE/extrinsic/ExtrinsicService.kt").readText()
        assertEquals(1, Regex("rpcCalls\\.submitAuthorizedExtrinsic\\(").findAll(service).count())
        // Its only caller is the block the gate runs.
        assertEquals(1, Regex("(?<!fun )signAndSend\\(").findAll(service).count())
        assertEquals(1, Regex("return gate\\.submit\\([^{]*\\{ [^}]*signAndSend\\(").findAll(service).count())
    }

    @Test
    fun `every service of the app gets the shared gate`() {
        assertEquals(
            setOf("common/src/main/java/jp/co/soramitsu/common/di/modules/CommonModule.kt"),
            sourcesWith("AccountSubmissionGate(") - "common/src/main/java/jp/co/soramitsu/common/submission/AccountSubmissionGate.kt"
        )
        assertEquals(emptySet<String>(), sourcesWith(": ExtrinsicSubmissionGate {") - "common/src/main/java/jp/co/soramitsu/common/submission/AccountSubmissionGate.kt")
    }

    private fun sourcesWith(vararg texts: String): Set<String> = root.listFiles().orEmpty()
        .filter { it.isDirectory && it.name !in setOf("test-shared") }
        .flatMap { module -> File(module, "src/main").walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") } }
        .filter { file -> file.readText().let { source -> texts.any(source::contains) } }
        .mapTo(mutableSetOf()) { it.relativeTo(root).invariantSeparatorsPath }

    private companion object {
        const val CORE = "src/main/java/jp/co/soramitsu/core"
        const val REQUESTS = "src/main/java/jp/co/soramitsu/fearless_utils/wsrpc/request/runtime/author"
    }
}

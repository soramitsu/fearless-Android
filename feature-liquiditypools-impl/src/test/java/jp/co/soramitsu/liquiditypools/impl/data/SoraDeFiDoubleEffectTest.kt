package jp.co.soramitsu.liquiditypools.impl.data

import jp.co.soramitsu.liquiditypools.impl.data.SoraDeFiRepositoryHarness.Companion.ACCOUNT_ADDRESS
import jp.co.soramitsu.runtime.multiNetwork.chain.model.soraMainChainId
import jp.co.soramitsu.testshared.submission.ExtrinsicNode
import jp.co.soramitsu.testshared.submission.walletExtrinsicService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.math.BigDecimal

/**
 * A liquidity or farming operation whose reply was lost showed a failure and could be confirmed again: both extrinsics
 * executed, so liquidity was added, removed, staked or withdrawn twice. Now one goes out.
 */
class SoraDeFiDoubleEffectTest {
    private val node = ExtrinsicNode()
    private val harness = SoraDeFiRepositoryHarness(walletExtrinsicService(node))
    private val pools = harness.poolsRepository()
    private val farms = harness.demeterRepository()

    @Test
    fun `liquidity confirmed again after a timeout is added once`() = runBlocking<Unit> {
        harness.authorize(harness.base, harness.target)

        node.assertSentOnceThoughConfirmedTwice("PoolXYK.deposit_liquidity") { addLiquidity() }
    }

    @Test
    fun `liquidity confirmed again after a timeout is removed once`() = runBlocking<Unit> {
        harness.authorize(harness.base, harness.target)

        node.assertSentOnceThoughConfirmedTwice("PoolXYK.withdraw_liquidity") { removeLiquidity() }
    }

    @Test
    fun `a Demeter deposit confirmed again after a timeout is made once`() = runBlocking<Unit> {
        harness.authorize(harness.base, harness.target, harness.reward)

        node.assertSentOnceThoughConfirmedTwice("DemeterFarmingPlatform.deposit") { deposit() }
    }

    @Test
    fun `a Demeter withdrawal confirmed again after a timeout is made once`() = runBlocking<Unit> {
        harness.authorize(harness.base, harness.target, harness.reward)

        node.assertSentOnceThoughConfirmedTwice("DemeterFarmingPlatform.withdraw") { withdraw() }
    }

    @Test
    fun `an unresolved deposit of liquidity also holds the account's farming`() = runBlocking<Unit> {
        harness.authorize(harness.base, harness.target, harness.reward)
        node.nextReply = ExtrinsicNode.Reply.LOST
        addLiquidity()

        val held = deposit()

        assertEquals(listOf(listOf("PoolXYK.deposit_liquidity")), node.executed.map { it.calls })
        assertEquals(ExtrinsicNode.UNRESOLVED, held.exceptionOrNull()?.message)
    }

    @Test
    fun `an operation that can no longer be included lets the next one go`() = runBlocking<Unit> {
        harness.authorize(harness.base, harness.target)
        node.nextReply = ExtrinsicNode.Reply.NEVER_ARRIVED
        addLiquidity()

        node.expire()
        addLiquidity().getOrThrow()

        assertEquals(1, node.executed.size)
    }

    private suspend fun addLiquidity(): Result<String> = checkNotNull(
        pools.observeAddLiquidity(
            chainId = soraMainChainId,
            address = ACCOUNT_ADDRESS,
            tokenBase = harness.base,
            tokenTarget = harness.target,
            amountBase = BigDecimal.ONE,
            amountTarget = BigDecimal.ONE,
            pairEnabled = true,
            pairPresented = true,
            slippageTolerance = 1.0
        )
    )

    private suspend fun removeLiquidity(): Result<String> = checkNotNull(
        pools.observeRemoveLiquidity(
            chainId = soraMainChainId,
            tokenBase = harness.base,
            tokenTarget = harness.target,
            markerAssetDesired = BigDecimal.ONE,
            firstAmountMin = BigDecimal.ONE,
            secondAmountMin = BigDecimal.ONE
        )
    )

    private suspend fun deposit(): Result<String> = farms.deposit(soraMainChainId, harness.farm, BigDecimal.ONE)

    private suspend fun withdraw(): Result<String> = farms.withdraw(soraMainChainId, harness.position, BigDecimal.ONE)
}

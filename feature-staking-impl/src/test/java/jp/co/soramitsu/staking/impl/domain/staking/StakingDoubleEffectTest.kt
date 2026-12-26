package jp.co.soramitsu.staking.impl.domain.staking

import io.mockk.coEvery
import io.mockk.mockk
import java.math.BigInteger
import jp.co.soramitsu.core.extrinsic.ExtrinsicService
import jp.co.soramitsu.core.extrinsic.MutationExecutionGuard
import jp.co.soramitsu.fearless_utils.runtime.RuntimeSnapshot
import jp.co.soramitsu.fearless_utils.runtime.definitions.dynamic.DynamicTypeResolver
import jp.co.soramitsu.fearless_utils.runtime.definitions.registry.TypeRegistry
import jp.co.soramitsu.fearless_utils.runtime.definitions.registry.v13Preset
import jp.co.soramitsu.fearless_utils.runtime.definitions.types.primitives.FixedByteArray
import jp.co.soramitsu.fearless_utils.runtime.definitions.types.primitives.u128
import jp.co.soramitsu.fearless_utils.runtime.metadata.ExtrinsicMetadata
import jp.co.soramitsu.fearless_utils.runtime.metadata.RuntimeMetadata
import jp.co.soramitsu.fearless_utils.runtime.metadata.module.FunctionArgument
import jp.co.soramitsu.fearless_utils.runtime.metadata.module.MetadataFunction
import jp.co.soramitsu.fearless_utils.runtime.metadata.module.Module
import jp.co.soramitsu.runtime.ext.addressOf
import jp.co.soramitsu.staking.api.data.StakingSharedState
import jp.co.soramitsu.staking.api.domain.model.StakingState
import jp.co.soramitsu.staking.impl.StakingLaneFixtures
import jp.co.soramitsu.staking.impl.data.network.blockhain.calls.bondMore
import jp.co.soramitsu.staking.impl.data.network.blockhain.calls.parachainDelegatorBondMore
import jp.co.soramitsu.staking.impl.data.network.blockhain.calls.rebond
import jp.co.soramitsu.staking.impl.data.network.blockhain.calls.unbond
import jp.co.soramitsu.staking.impl.data.repository.StakingPoolApi
import jp.co.soramitsu.staking.impl.domain.staking.bond.BondMoreInteractor
import jp.co.soramitsu.staking.impl.domain.staking.rebond.RebondInteractor
import jp.co.soramitsu.staking.impl.domain.staking.unbond.UnbondInteractor
import jp.co.soramitsu.testshared.submission.ExtrinsicNode
import jp.co.soramitsu.testshared.submission.walletExtrinsicService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A staking operation whose reply was lost showed a failure and could be confirmed again: both extrinsics executed, so
 * twice the amount was bonded, unbonded or rebonded. Now one goes out.
 */
class StakingDoubleEffectTest {
    private val node = ExtrinsicNode(poolRuntime())
    private val extrinsics: ExtrinsicService = walletExtrinsicService(node)
    private val chain = StakingLaneFixtures.chain()
    private val account = StakingLaneFixtures.accountId
    private val address = chain.addressOf(account)
    private val stash = StakingState.Stash.None(chain, account, account, account)
    private val selection = mockk<StakingSharedState> { coEvery { chain() } returns this@StakingDoubleEffectTest.chain }
    private val amount = StakingLaneFixtures.planks(1)
    private val pool = StakingPoolApi(extrinsics, selection, mockk(), mockk(), mockk())

    @Test
    fun `a bond confirmed again after a timeout adds its amount once`() = runBlocking<Unit> {
        node.assertSentOnceThoughConfirmedTwice("Staking.bond_extra") { bondExtra() }
    }

    @Test
    fun `a delegation confirmed again after a timeout adds its amount once`() = runBlocking<Unit> {
        node.assertSentOnceThoughConfirmedTwice("ParachainStaking.delegator_bond_more") {
            BondMoreInteractor(extrinsics, selection).bondMore(address) { parachainDelegatorBondMore("0x" + "05".repeat(20), amount) }
        }
    }

    @Test
    fun `an unbond confirmed again after a timeout unbonds once`() = runBlocking<Unit> {
        node.assertSentOnceThoughConfirmedTwice("Staking.unbond") { unbondStake() }
    }

    @Test
    fun `a rebond confirmed again after a timeout rebonds once`() = runBlocking<Unit> {
        node.assertSentOnceThoughConfirmedTwice("Staking.rebond") {
            RebondInteractor(extrinsics, selection).rebond(stash) { rebond(amount) }
        }
    }

    @Test
    fun `a pool bond confirmed again after a timeout adds its amount once`() = runBlocking<Unit> {
        node.assertSentOnceThoughConfirmedTwice("NominationPools.bond_extra") { pool.bondExtra(address, amount) }
    }

    @Test
    fun `a pool unbond confirmed again after a timeout unbonds once`() = runBlocking<Unit> {
        node.assertSentOnceThoughConfirmedTwice("NominationPools.unbond") { pool.unbond(address, amount) }
    }

    @Test
    fun `an unresolved bond also holds the account's unbond and its pool`() = runBlocking<Unit> {
        node.nextReply = ExtrinsicNode.Reply.LOST
        bondExtra()

        val held = listOf(unbondStake(), pool.bondExtra(address, amount))

        assertEquals(listOf(listOf("Staking.bond_extra")), node.executed.map { it.calls })
        assertEquals(List(2) { ExtrinsicNode.UNRESOLVED }, held.map { it.exceptionOrNull()?.message })
    }

    private suspend fun bondExtra() = BondMoreInteractor(extrinsics, selection).bondMore(address) { bondMore(amount) }

    private suspend fun unbondStake() = UnbondInteractor(extrinsics).unbond(stash, WALLET, { true }, { AllowAll }) { unbond(amount) }

    private object AllowAll : MutationExecutionGuard {
        override fun <T> runIfAuthorized(intentSha256: String, operation: () -> T): T = operation()
    }

    private companion object {
        const val WALLET = 42L

        /** Relay-chain metadata with the pool call that is encoded from its declared member type. */
        fun poolRuntime(): RuntimeSnapshot {
            val unbond = MetadataFunction(
                "unbond",
                listOf(FunctionArgument("member_account", FixedByteArray("AccountId", 32)), FunctionArgument("unbonding_points", u128)),
                emptyList(),
                39 to 3
            )
            val pools = Module(
                "NominationPools", null, mapOf("unbond" to unbond), emptyMap(), emptyMap(), emptyMap(), BigInteger.valueOf(39)
            )
            return RuntimeSnapshot(
                TypeRegistry(v13Preset(), DynamicTypeResolver.defaultCompoundResolver()),
                RuntimeMetadata(BigInteger.valueOf(14), mapOf(pools.name to pools), ExtrinsicMetadata(BigInteger.valueOf(4), emptyList()))
            )
        }
    }
}

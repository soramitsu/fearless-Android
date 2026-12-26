package jp.co.soramitsu.liquiditypools.impl.data

import jp.co.soramitsu.core.extrinsic.ExtrinsicService
import jp.co.soramitsu.runtime.multiNetwork.chain.model.soraMainChainId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.mock
import java.math.BigDecimal
import java.math.BigInteger
import jp.co.soramitsu.core.models.Asset as CoreAsset

class SoraDeFiRepositorySubmissionBoundaryTest {

    @Test
    fun `add liquidity rejects a selected account change after fee estimation`() = runBlocking {
        val harness = Harness()
        harness.rejectFinalReauthorization(harness.base, harness.target)

        val result = harness.poolsRepository().observeAddLiquidity(
            chainId = soraMainChainId,
            address = SoraDeFiRepositoryHarness.ACCOUNT_ADDRESS,
            tokenBase = harness.base,
            tokenTarget = harness.target,
            amountBase = BigDecimal.ONE,
            amountTarget = BigDecimal.ONE,
            pairEnabled = true,
            pairPresented = true,
            slippageTolerance = 1.0
        )

        harness.assertRejectedAtFinalBoundary(result)
    }

    @Test
    fun `remove liquidity rejects a selected account change after fee estimation`() = runBlocking {
        val harness = Harness()
        harness.rejectFinalReauthorization(harness.base, harness.target)

        val result = harness.poolsRepository().observeRemoveLiquidity(
            chainId = soraMainChainId,
            tokenBase = harness.base,
            tokenTarget = harness.target,
            markerAssetDesired = BigDecimal.ONE,
            firstAmountMin = BigDecimal.ONE,
            secondAmountMin = BigDecimal.ONE
        )

        harness.assertRejectedAtFinalBoundary(result)
    }

    @Test
    fun `Demeter deposit rejects a selected account change after fee estimation`() = runBlocking {
        val harness = Harness()
        harness.rejectFinalReauthorization(harness.base, harness.target, harness.reward)

        val result = harness.demeterRepository().deposit(
            chainId = soraMainChainId,
            pool = harness.farm,
            amount = BigDecimal.ONE
        )

        harness.assertRejectedAtFinalBoundary(result)
    }

    @Test
    fun `Demeter withdraw rejects a selected account change after fee estimation`() = runBlocking {
        val harness = Harness()
        harness.rejectFinalReauthorization(harness.base, harness.target, harness.reward)

        val result = harness.demeterRepository().withdraw(
            chainId = soraMainChainId,
            pool = harness.position,
            amount = BigDecimal.ONE
        )

        harness.assertRejectedAtFinalBoundary(result)
    }

    @Test
    fun `Demeter claim rejects a selected account change after fee estimation`() = runBlocking {
        val harness = Harness()
        harness.rejectFinalReauthorization(harness.base, harness.target, harness.reward)

        val result = harness.demeterRepository().claimRewards(
            chainId = soraMainChainId,
            pool = harness.position
        )

        harness.assertRejectedAtFinalBoundary(result)
    }

    private class Harness {
        private var authorizeAttempts = 0
        private var estimateAttempts = 0
        private var submitAttempts = 0
        private val extrinsicService: ExtrinsicService = Mockito.mock(
            ExtrinsicService::class.java
        ) { invocation ->
            when (invocation.method.name) {
                "estimateFee" -> {
                    estimateAttempts++
                    BigInteger.TEN
                }

                "submitExtrinsic" -> {
                    submitAttempts++
                    Mockito.RETURNS_DEFAULTS.answer(invocation)
                }

                else -> Mockito.RETURNS_DEFAULTS.answer(invocation)
            }
        }
        private val repositories = SoraDeFiRepositoryHarness(extrinsicService)
        val base = repositories.base
        val target = repositories.target
        val reward = repositories.reward
        val farm = repositories.farm
        val position = repositories.position

        suspend fun rejectFinalReauthorization(vararg assets: CoreAsset) = repositories.authorize(*assets) { attempt ->
            authorizeAttempts = attempt
            if (attempt == FINAL_AUTHORIZATION_ATTEMPT) throw IllegalStateException(LATE_IDENTITY_FAILURE)
        }

        fun poolsRepository() = repositories.poolsRepository()

        fun demeterRepository() = repositories.demeterRepository()

        fun assertRejectedAtFinalBoundary(result: Result<String>?) {
            val requiredResult = requireNotNull(result)
            assertTrue(requiredResult.isFailure)
            assertEquals(LATE_IDENTITY_FAILURE, requiredResult.exceptionOrNull()?.message)
            assertEquals(FINAL_AUTHORIZATION_ATTEMPT, authorizeAttempts)
            assertEquals(1, estimateAttempts)
            assertEquals(0, submitAttempts)
        }
    }

    private companion object {
        const val FINAL_AUTHORIZATION_ATTEMPT = 3
        const val LATE_IDENTITY_FAILURE = "The selected SORA account changed at the final boundary"
    }
}

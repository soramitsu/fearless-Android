package jp.co.soramitsu.core.extrinsic

import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.core.rpc.RpcCalls

/** The service without a record of its account; the only part of the reconnect test that differs from a770b6a00. */
internal fun testExtrinsicService(rpcCalls: RpcCalls, keys: KeypairProvider, factory: ExtrinsicBuilderFactory) =
    ExtrinsicService(rpcCalls, keys, factory, PassThroughGate)

package jp.co.soramitsu.polkaswap.impl.data

import io.emeraldpay.polkaj.scale.ScaleCodecReader
import jp.co.soramitsu.common.utils.system
import jp.co.soramitsu.core.rpc.FinalizedExtrinsicReader.DispatchEvents
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import jp.co.soramitsu.fearless_utils.runtime.RuntimeSnapshot
import jp.co.soramitsu.fearless_utils.runtime.definitions.dynamic.DynamicTypeResolver
import jp.co.soramitsu.fearless_utils.runtime.definitions.registry.TypeRegistry
import jp.co.soramitsu.fearless_utils.runtime.definitions.registry.v14Preset
import jp.co.soramitsu.fearless_utils.runtime.definitions.types.bytes
import jp.co.soramitsu.fearless_utils.runtime.definitions.types.composite.DictEnum
import jp.co.soramitsu.fearless_utils.runtime.definitions.types.composite.Struct
import jp.co.soramitsu.fearless_utils.runtime.definitions.v14.TypesParserV14
import jp.co.soramitsu.fearless_utils.runtime.metadata.RuntimeMetadataReader
import jp.co.soramitsu.fearless_utils.runtime.metadata.builder.VersionedRuntimeBuilder
import jp.co.soramitsu.fearless_utils.runtime.metadata.storage

/** Decode the whole vector with the executing runtime's portable types, without current chain overrides. */
internal fun DispatchEvents.swapDispatch(index: Int): SwapOutcome {
    require(index >= 0 && parentMetadata.startsWith("0x6d657461", ignoreCase = true))
    val metadata = RuntimeMetadataReader.read(parentMetadata)
    val types = TypesParserV14.parse(checkNotNull(metadata.lookup), v14Preset()).typePreset
    val registry = TypeRegistry(types, DynamicTypeResolver.defaultCompoundResolver())
    val runtime = RuntimeSnapshot(registry, VersionedRuntimeBuilder.buildMetadata(metadata, registry))
    val type = checkNotNull(runtime.metadata.system().storage("Events").type.value)
    val bytes = events.fromHex()
    val reader = ScaleCodecReader(bytes)
    val records = type.decode(reader, runtime) as List<*>
    check(!reader.hasNext() && type.bytes(runtime, records).contentEquals(bytes))

    return records.mapNotNull { record ->
        val fields = (record as Struct.Instance).mapping
        val phase = fields.getValue("phase") as DictEnum.Entry<*>
        if (phase.name != "ApplyExtrinsic" || phase.value != index.toBigInteger()) return@mapNotNull null
        val pallet = fields.getValue("event") as DictEnum.Entry<*>
        if (pallet.name != "System") return@mapNotNull null
        when ((pallet.value as DictEnum.Entry<*>).name) {
            "ExtrinsicSuccess" -> SwapOutcome.DISPATCH_SUCCEEDED
            "ExtrinsicFailed" -> SwapOutcome.DISPATCH_FAILED
            else -> null
        }
    }.singleOrNull() ?: SwapOutcome.INCLUDED
}

package jp.co.soramitsu.nft.impl.domain

import io.mockk.every
import io.mockk.mockk
import jp.co.soramitsu.common.data.storage.Preferences

/** Durable send records kept in [values] for the test. */
internal fun nftJournalStorage(values: MutableMap<String, String> = mutableMapOf()): Preferences {
    val store = mockk<Preferences>()
    every { store.getString(any()) } answers { values[firstArg<String>()] }
    every { store.replaceStringsDurably(any(), any()) } answers {
        values.putAll(firstArg<Map<String, String>>())
        secondArg<Set<String>>().forEach(values::remove)
        true
    }
    return store
}

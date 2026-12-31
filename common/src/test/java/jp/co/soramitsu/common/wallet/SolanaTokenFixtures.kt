package jp.co.soramitsu.common.wallet

import java.util.Base64

/** Token-2022 account bytes: three mints as mainnet returned them at slot 488017463, and hand-made extension lists. */
internal object SolanaTokenFixtures {
    private const val BASE_LENGTH = 165

    /** A mint with 6 decimals. With [extensions], padded and marked as a Token-2022 mint. */
    fun mint(size: Int = 82, extensions: ByteArray = byteArrayOf()): ByteArray {
        val plain = ByteArray(size).also { it[44] = 6; it[45] = 1 }
        return if (extensions.isEmpty()) plain else plain.copyOf(BASE_LENGTH) + 1 + extensions
    }

    /** One extension: type and length, both two bytes with the low one first, then the value. */
    fun extension(type: Int, value: ByteArray): ByteArray =
        byteArrayOf(type.toByte(), (type shr 8).toByte(), value.size.toByte(), (value.size shr 8).toByte()) + value

    /** PayPal USD: close authority, permanent delegate, a zero fee, confidential transfers, an empty hook and metadata. */
    val PYUSD: ByteArray by lazy {
        Base64.getDecoder().decode(
            "AQAAALiUR3j6qjM6rsRVVI5a6c6J+J3BH9vQQ7CNu0TnqQE4mvG6ZBd+AgAGAQEAAAAXhTJh72q4Uypn8FOGWq0xKT/PB88SCrW5oVcGVI3AKwAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAQMAIAAXhTJh72q4Uypn8FOGWq0xKT/PB88SCrW5oVcGVI3AKwwAIAAXhTJh" +
            "72q4Uypn8FOGWq0xKT/PB88SCrW5oVcGVI3AKwEAbAAXhTJh72q4Uypn8FOGWq0xKT/PB88SCrW5oVcGVI3AKxeFMmHvarhTKmfwU4ZarTEpP88HzxIKtbmhVwZUjcArAAAAAAAAAABd" +
            "AgAAAAAAAAAAAAAAAAAAAABdAgAAAAAAAAAAAAAAAAAAAAAEAEEAF4UyYe9quFMqZ/BThlqtMSk/zwfPEgq1uaFXBlSNwCsAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAQ" +
            "AIEAF4UyYe9quFMqZ/BThlqtMSk/zwfPEgq1uaFXBlSNwCscN+ZDO3ME3YJzeuQNm4vzxJ9bDmxJqNUzKLPlBpAcVwEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAADgBAABeFMmHvarhTKmfwU4ZarTEpP88HzxIKtbmhVwZUjcArAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAASAEAAF4UyYe9q" +
            "uFMqZ/BThlqtMSk/zwfPEgq1uaFXBlSNwCsXkkg7bIoqh7dHHYFPlZH5OVyECpzj2fTVun06S4p0nhMArgAXhTJh72q4Uypn8FOGWq0xKT/PB88SCrW5oVcGVI3AKxeSSDtsiiqHt0cd" +
            "gU+Vkfk5XIQKnOPZ9NW6fTpLinSeCgAAAFBheVBhbCBVU0QFAAAAUFlVU0RPAAAAaHR0cHM6Ly90b2tlbi1tZXRhZGF0YS5wYXhvcy5jb20vcHl1c2RfbWV0YWRhdGEvcHJvZC9zb2xh" +
            "bmEvcHl1c2RfbWV0YWRhdGEuanNvbgAAAAA="
        )
    }

    /** BonkEarn, which takes a fee from every transfer. */
    val BERN: ByteArray by lazy {
        Base64.getDecoder().decode(
            "AAAAAF6FlBDp84quKJTnIC3eZq7d8SbOoKlPCfCAsA30E9mWwtqIs7xVAAAFAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAQEAbACeKux3o+tagQ3C+8+h6rzjZF5OhOga4vLWDtM8fM7af54q7Hej61qB" +
            "DcL7z6HqvONkXk6E6Bri8tYO0zx8ztp/evwDAAAAAABwAgAAAAAAAACg3sWtyTU2pAG6AgAAAAAAAACg3sWtyTU2DQE="
        )
    }

    /** A tokenized stock whose shown amount is the raw one times a multiplier. */
    val TSLAX: ByteArray by lazy {
        Base64.getDecoder().decode(
            "AQAAAGVqQkIv6okUBqQZ0dHeCPQqhHlBtaGulevOYZrDFyk0BxZgjOIUAAAIAQEAAAB3AIFDZ6NnaT+OVNGHU009i1Jy4lYfCo9kFHlnTpMlIQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAARIAQADU3/lsZTjnMy8xxz8JLyP0lGCJJgSEIQhzEt5loblMgwfoNYJBH+oU" +
            "gvCZS4CqUSqXyU8l3yg77Fpno4H8hitKDAAgANTf+WxlOOczLzHHPwkvI/SUYIkmBIQhCHMS3mWhuUyDBgABAAEZADgABm9ZIlHMR3R4JaWa0UIupDVz9SjaXe4q94ErMU+ZReMAAAAA" +
            "AADwPwAAAAAAAAAAAAAAAAAA8D8aACEAdwCBQ2ejZ2k/jlTRh1NNPYtScuJWHwqPZBR5Z06TJSEABABBANTf+WxlOOczLzHHPwkvI/SUYIkmBIQhCHMS3mWhuUyDAAAAAAAAAAAAAAAA" +
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAADgBAANTf+WxlOOczLzHHPwkvI/SUYIkmBIQhCHMS3mWhuUyDAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAATAKUA1N/5bGU45zMvMcc/" +
            "CS8j9JRgiSYEhCEIcxLeZaG5TIMH6DWCQR/qFILwmUuAqlEql8lPJd8oO+xaZ6OB/IYrSgwAAABUZXNsYSB4U3RvY2sFAAAAVFNMQXhEAAAAaHR0cHM6Ly94c3RvY2tzLW1ldGFkYXRh" +
            "LmJhY2tlZC5maS90b2tlbnMvU29sYW5hL1RTTEF4L21ldGFkYXRhLmpzb24AAAAA"
        )
    }
}

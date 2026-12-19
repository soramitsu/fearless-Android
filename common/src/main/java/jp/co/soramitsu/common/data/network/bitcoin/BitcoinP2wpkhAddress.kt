package jp.co.soramitsu.common.data.network.bitcoin

/** Restricts wallet-owned inputs and change to the type supported by the signer. */
object BitcoinP2wpkhAddress {
    /** Checks case, network, checksum, witness version and canonical padding before normalizing. */
    fun normalize(address: String, network: BitcoinIndexerRoutes.Network): String {
        val decoded = BitcoinPaymentAddress.decode(address, network)
        require(decoded.type == BitcoinPaymentAddress.Type.P2WPKH)
        return decoded.address
    }
}

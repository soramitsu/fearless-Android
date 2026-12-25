import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.hyperledger.iroha.sdk.address.AccountAddress;
import org.hyperledger.iroha.sdk.core.model.Executable;
import org.hyperledger.iroha.sdk.core.model.FeeChargeKind;
import org.hyperledger.iroha.sdk.core.model.FeeChargeLimit;
import org.hyperledger.iroha.sdk.core.model.FeePaymentIntent;
import org.hyperledger.iroha.sdk.core.model.NetworkId;
import org.hyperledger.iroha.sdk.core.model.TransactionPayload;
import org.hyperledger.iroha.sdk.core.model.instructions.TransferWirePayloadEncoder;
import org.hyperledger.iroha.sdk.crypto.IrohaHash;
import org.hyperledger.iroha.sdk.tx.SignedTransactionHasher;
import org.hyperledger.iroha.sdk.tx.norito.NoritoException;
import org.hyperledger.iroha.sdk.tx.norito.NoritoJavaCodecAdapter;
import org.hyperledger.iroha.sdk.tx.norito.SignedTransactionEncoder;

/**
 * Offline JDK 21 test for a separately built candidate SDK. Never linked into the app or the pinned bridge.
 * An SDK writes one data model, so name a ledger that has it: `taira` or `nexus`, both of data model 4 now, or
 * `taira-reset`, the Taira ledger of 22 December 2026 with data model 5, which the app does not pin.
 */
class IrohaSdkWireParity {
    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Name the ledger: taira, nexus or taira-reset");
        switch (args[0]) {
            case "taira" -> verify("taira", 4, 369, "6TEAJqbb8oEPmLncoNiMRbLEK6tw",
                    "hash:4978D0BD15FC32B834672B27BBD8A03653B1DF060A1EEE7E9374D29AF3886D91#6774",
                    "dc851263d6f0b45626b82aa40475ca01a2e30beb455c72e78bd8410c3bf7ae38",
                    "0d13b33099738791e497d16c64d90115d3ddab50abffff887821ffd3c6d4ccd5");
            case "taira-reset" -> verify("taira", 5, 369, "6TEAJqbb8oEPmLncoNiMRbLEK6tw",
                    "hash:2536F59628AD89451C8B54A43AD37D59C7A002381D38041A682624624FFAEE5B#21F5",
                    "82553f5cc11e454fe7157cb4e62369c0445a687b40370dd5be09511964d0405b",
                    "b30ef0d29b10d8e0090e882a498f1fd07b808ce3edd19a4022c4289b74652efb");
            case "nexus" -> verify("nexus", 4, 753, "6QkzMtaz7jvBUWnMcuqmR59X4JU2",
                    "hash:92BA5E1F9D6327C0CF8591C9F879D9F2F2A87C2B43EFEC86B3717138B6719BD3#FE85",
                    "5162f631cd46186c28a235dab5323c380647e64cc5753a27779eecb1d09b384c",
                    "da852fde6ccab6a8b39c4afade04d37d71df4e6038bb8d43964aa0bf3a1dbf93");
            default -> throw new IllegalArgumentException("Name the ledger: taira, nexus or taira-reset");
        }
    }

    private static void verify(String name, int model, int prefix, String xor, String network, String sha256, String intent)
            throws Exception {
        var directory = Path.of("feature-irohaconnect-impl/src/test/resources/irohaconnect");
        var vector = Files.readString(directory.resolve("iroha-v" + model + "-" + name + ".b64"));
        var bytes = Base64.getDecoder().decode(vector.strip());
        var hex = HexFormat.of();
        if (!(Base64.getEncoder().encodeToString(bytes) + "\n").equals(vector)
                || !sha256.equals(hex.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))) {
            throw new AssertionError(name + " signed fixture changed");
        }

        var signed = SignedTransactionEncoder.decodeVersioned(bytes);
        var bare = SignedTransactionEncoder.encode(signed);
        var codec = new NoritoJavaCodecAdapter(prefix);
        var payload = codec.decodeTransaction(signed.encodedPayload());
        var fee = FeePaymentIntent.authority(List.of(new FeeChargeLimit(FeeChargeKind.NEXUS, xor, "0.01")));
        // Build the same transfer independently from the first two public Universal Wallet vectors.
        var publicKey = hex.parseHex("8dea60946dd00558e61254c7aadeccabd1e39d5b9a12a45b678e22209f19426f");
        var recipient = hex.parseHex("9a676c350154f7b7183c5b2f44a49f926a75967260840f43062afdcf4259b995");
        var sender = AccountAddress.fromAccount(publicKey, "ed25519").toI105(prefix);
        var destination = AccountAddress.fromAccount(recipient, "ed25519").toI105(prefix);
        var transfer = TransferWirePayloadEncoder.encodeAssetTransfer(xor + "#" + sender, "0.5", destination);
        var expected = new TransactionPayload(NetworkId.parse(network), sender, 1_797_033_600_000L,
                Executable.instructions(List.of(transfer)), 60_000L, null, fee, Map.of(), null);
        if (!Arrays.equals(codec.encodeTransaction(expected), signed.encodedPayload())
                || !sender.equals(payload.getAuthority())) {
            throw new AssertionError(name + " SDK and wallet encoded different transfers");
        }
        if (!Arrays.equals(bytes, SignedTransactionEncoder.encodeVersioned(signed))
                || !Arrays.equals(bare, Arrays.copyOfRange(bytes, 1, bytes.length))
                || !network.equals(payload.getNetworkId().getLiteral()) || !fee.equals(payload.getFeePayment())
                || !intent.equals(SignedTransactionHasher.hashHex(signed))
                || !intent.equals(SignedTransactionHasher.hashCanonicalHex(bare))) {
            throw new AssertionError(name + " envelope, network, fee or intent mismatch");
        }

        var spki = hex.parseHex("302a300506032b6570032100" + hex.formatHex(publicKey));
        var key = KeyFactory.getInstance("Ed25519", "SunEC").generatePublic(new X509EncodedKeySpec(spki));
        var verifier = Signature.getInstance("Ed25519", "SunEC");
        var digest = IrohaHash.prehash(signed.encodedPayload());
        verifier.initVerify(key);
        verifier.update(digest);
        if (!verifier.verify(signed.signature())) throw new AssertionError(name + " invalid signature");

        // Changing the proof leaves the intent intact, but the authorization must fail.
        var altered = signed.signature().clone();
        altered[32] ^= 1;
        var changed = signed.toBuilder().setSignature(altered).build();
        verifier.update(digest);
        if (verifier.verify(changed.signature()) || !intent.equals(SignedTransactionHasher.hashHex(changed))) {
            throw new AssertionError(name + " signature and transaction identity conflated");
        }
        var wrongVersion = bytes.clone();
        wrongVersion[0] = 2;
        for (var bad : List.of(wrongVersion, Arrays.copyOf(bytes, bytes.length - 1), Arrays.copyOf(bytes, bytes.length + 1))) {
            try {
                SignedTransactionEncoder.decodeVersioned(bad);
                throw new AssertionError(name + " accepted malformed envelope");
            } catch (NoritoException rejected) {
                // Only explicit codec rejection counts.
            }
        }
        System.out.println(name + " " + bytes.length + " bytes, SDK intent " + intent + " passed");
    }
}

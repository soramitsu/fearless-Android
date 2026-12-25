import java.io.File;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;

import jp.co.soramitsu.common.utils.IrohaAddressCodec;
import jp.co.soramitsu.irohaconnect.impl.review.IrohaConnectTransactionExpectation;
import jp.co.soramitsu.irohaconnect.impl.review.IrohaNativeTransferCodec;
import jp.co.soramitsu.irohaconnect.impl.review.IrohaNativeTransferCodec.Quote;
import jp.co.soramitsu.irohaconnect.impl.review.IrohaNativeTransferCodec.Request;
import jp.co.soramitsu.irohaconnect.impl.review.IrohaNativeTransferCodec.Signed;
import jp.co.soramitsu.irohaconnect.impl.review.IrohaNativeTransferCodec.Terms;

/** Exercises Android's actual payment codec on the pinned ledgers, both of data model 4, using only immutable public fixtures. No signing or HTTP. */
public final class IrohaAndroidWireProbe {
    private static final long CLOCK = 1_797_033_600_000L;
    private static final String SENDER = "8dea60946dd00558e61254c7aadeccabd1e39d5b9a12a45b678e22209f19426f";
    private static final String RECIPIENT = "9a676c350154f7b7183c5b2f44a49f926a75967260840f43062afdcf4259b995";
    private static final IrohaNativeTransferCodec CODEC = IrohaNativeTransferCodec.INSTANCE;

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Expected the public vector directory");
        verify(args[0], "taira", 4, 369, "6TEAJqbb8oEPmLncoNiMRbLEK6tw",
                "hash:4978D0BD15FC32B834672B27BBD8A03653B1DF060A1EEE7E9374D29AF3886D91#6774",
                "dc851263d6f0b45626b82aa40475ca01a2e30beb455c72e78bd8410c3bf7ae38",
                "0d13b33099738791e497d16c64d90115d3ddab50abffff887821ffd3c6d4ccd5");
        verify(args[0], "nexus", 4, 753, "6QkzMtaz7jvBUWnMcuqmR59X4JU2",
                "hash:92BA5E1F9D6327C0CF8591C9F879D9F2F2A87C2B43EFEC86B3717138B6719BD3#FE85",
                "5162f631cd46186c28a235dab5323c380647e64cc5753a27779eecb1d09b384c",
                "da852fde6ccab6a8b39c4afade04d37d71df4e6038bb8d43964aa0bf3a1dbf93");
    }

    private static void verify(String directory, String name, int model, int prefix, String asset, String network,
                               String sha256, String intent) throws Exception {
        byte[] file = Files.readAllBytes(new File(directory, "iroha-v" + model + "-" + name + ".b64").toPath());
        byte[] wire = Base64.getDecoder().decode(Arrays.copyOf(file, file.length - 1));
        if (file[file.length - 1] != '\n' || wire.length != (model == 5 ? 653 : 665)
                || !Arrays.equals(Base64.getEncoder().encode(wire), Arrays.copyOf(file, file.length - 1))
                || !sha256.equals(hex(MessageDigest.getInstance("SHA-256").digest(wire)))) {
            throw new AssertionError(name + " fixture changed");
        }

        // Offsets apply only to these two exact, digest-pinned public envelopes.
        byte[] signature = new byte[64];
        for (int i = 0; i < signature.length; i++) {
            if (wire[13 + i * 2] != 1) throw new AssertionError("unexpected signature framing");
            signature[i] = wire[14 + i * 2];
        }
        String sender = IrohaAddressCodec.INSTANCE.encode(SENDER, prefix, null);
        String recipient = IrohaAddressCodec.INSTANCE.encode(RECIPIENT, prefix, null);
        IrohaConnectTransactionExpectation expected =
                new IrohaConnectTransactionExpectation(network, prefix, sender, SENDER);
        Request request = new Request(expected, recipient, "0.5", CLOCK);
        Terms terms = terms(network, model, prefix, asset, "0.001");
        Quote quote = CODEC.quote(request, terms);
        Signed signed = CODEC.finalize(quote, terms, signature, CLOCK + 59_999L);
        if (!"0.01".equals(quote.getFee()) || quote.getFrameBytes() != (model == 5 ? 547 : 560)
                || !Arrays.equals(signed.getBytes(), wire) || !intent.equals(signed.getTransactionHashHex())) {
            throw new AssertionError(name + " did not reproduce the fee, wire and intent");
        }

        byte[] altered = signature.clone();
        altered[17] ^= 1;
        reject(() -> CODEC.finalize(quote, terms, altered, CLOCK), "altered proof");
        reject(() -> CODEC.finalize(quote, terms, signature, CLOCK - 1), "future creation time");
        reject(() -> CODEC.finalize(quote, terms, signature, CLOCK + 60_000L), "expired approval");
        reject(() -> CODEC.finalize(quote, terms(network, model, prefix, asset, "0.002"), signature, CLOCK), "changed fee");
        reject(() -> CODEC.quote(request, terms(network, model, prefix == 369 ? 753 : 369, asset, "0.001")), "wrong ledger");
        reject(() -> CODEC.quote(request, terms(network, 9 - model, prefix, asset, "0.001")), "wrong data model");
        System.out.println(name + " " + wire.length + " bytes, intent " + intent + ", 6 refusals passed");
    }

    private static Terms terms(String network, int model, int prefix, String asset, String unitFee) {
        return new Terms(network, prefix, model, "7ab5ff9c572efb316deac478f19209c5",
                asset, 9, asset, "0", "0", unitFee, "0.00005", true);
    }

    private static String hex(byte[] bytes) {
        StringBuilder encoded = new StringBuilder();
        for (byte b : bytes) {
            encoded.append(Character.forDigit((b & 255) >>> 4, 16)).append(Character.forDigit(b & 15, 16));
        }
        return encoded.toString();
    }

    private static void reject(Runnable operation, String label) {
        try {
            operation.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("accepted " + label);
    }
}

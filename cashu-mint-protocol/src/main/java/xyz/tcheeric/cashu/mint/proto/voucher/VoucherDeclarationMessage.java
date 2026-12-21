package xyz.tcheeric.cashu.mint.proto.voucher;

import lombok.NonNull;
import xyz.tcheeric.cashu.crypto.Schnorr;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The message an issuer signs to declare a redemption of its own voucher on one swap
 * (cashu-mint#610, R1 of the #540 design). Documented byte for byte in
 * {@code docs/voucher-redemption-declaration.md}; the wallet builds the same bytes.
 *
 * <pre>
 * msg = sha256( utf8("imani-redemption-v1")
 *            || utf8(voucher_id)                       exactly as sent in X-Cashu-Voucher-Redemption
 *            || u64_be(credited_sats)
 *            || sha256(Y_1 || ... || Y_n)              33-byte compressed Ys, sorted ascending bytewise
 *            || sha256(B_1 || ... || B_m) )            33-byte compressed B_, in request order
 * sig = BIP-340 over the 32-byte msg (no further hashing), by the x-only key issuerId
 * </pre>
 */
public final class VoucherDeclarationMessage {

    /** The domain separation tag. */
    public static final String TAG = "imani-redemption-v1";

    private static final Pattern X_ONLY = Pattern.compile("[0-9a-fA-F]{64}");
    private static final Pattern SIG = Pattern.compile("[0-9a-fA-F]{128}");
    private static final HexFormat HEX = HexFormat.of();

    private VoucherDeclarationMessage() {
    }

    /**
     * Builds the 32-byte message.
     *
     * @param voucherId    the voucher id as declared
     * @param creditedSats the declared sats
     * @param inputYs      each input's Y, 33-byte compressed, any order
     * @param outputs      each output's B_, 33-byte compressed, in request order
     */
    public static byte[] of(@NonNull String voucherId, long creditedSats,
                            @NonNull List<byte[]> inputYs, @NonNull List<byte[]> outputs) {
        List<byte[]> sorted = new ArrayList<>(inputYs);
        sorted.sort(java.util.Arrays::compareUnsigned);
        ByteArrayOutputStream preimage = new ByteArrayOutputStream();
        preimage.writeBytes(TAG.getBytes(StandardCharsets.UTF_8));
        preimage.writeBytes(voucherId.getBytes(StandardCharsets.UTF_8));
        preimage.writeBytes(ByteBuffer.allocate(8).putLong(creditedSats).array());
        preimage.writeBytes(sha256(concat(sorted)));
        preimage.writeBytes(sha256(concat(outputs)));
        return sha256(preimage.toByteArray());
    }

    /** @return whether the value is a 32-byte x-only key in hex */
    public static boolean isXOnlyHex(String value) {
        return value != null && X_ONLY.matcher(value.strip()).matches();
    }

    /** @return whether the value is a 64-byte signature in hex */
    public static boolean isSignatureHex(String value) {
        return value != null && SIG.matcher(value.strip()).matches();
    }

    /** Verifies a BIP-340 signature over {@code msg}; false on any malformed input. */
    public static boolean verify(byte[] msg, String xOnlyHex, String sigHex) {
        if (!isXOnlyHex(xOnlyHex) || !isSignatureHex(sigHex)) {
            return false;
        }
        try {
            return Schnorr.verify(msg, HEX.parseHex(xOnlyHex.strip().toLowerCase()),
                    HEX.parseHex(sigHex.strip().toLowerCase()));
        } catch (Exception invalid) {
            return false;
        }
    }

    private static byte[] concat(List<byte[]> parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        parts.forEach(out::writeBytes);
        return out.toByteArray();
    }

    static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException everyJvmHasIt) {
            throw new IllegalStateException(everyJvmHasIt);
        }
    }
}

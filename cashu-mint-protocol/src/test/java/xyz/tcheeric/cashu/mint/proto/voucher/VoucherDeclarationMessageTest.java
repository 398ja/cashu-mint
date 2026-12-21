package xyz.tcheeric.cashu.mint.proto.voucher;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import xyz.tcheeric.cashu.crypto.Schnorr;

/**
 * Pins the cashu-mint#610 signing message byte for byte. The vector is the one in
 * docs/reference/voucher-redemption-declaration.md; the wallet's test uses the same one.
 */
class VoucherDeclarationMessageTest {

  static final HexFormat HEX = HexFormat.of();
  static final String VOUCHER_ID = "0b6d4f0e-7a8c-4c2e-9d0a-5f3e2b1c4d6e";
  // Generator point G and 2G, compressed: valid points, in deliberately unsorted order.
  static final String Y_2G = "02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5";
  static final String Y_G = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798";
  // 3G
  static final String B_3G = "02f9308a019258c31049344f85f89d5229b531c845836f99b08601f113bce036f9";

  static byte[] vector() {
    return VoucherDeclarationMessage.of(VOUCHER_ID, 10L,
        List.of(HEX.parseHex(Y_2G), HEX.parseHex(Y_G)), List.of(HEX.parseHex(B_3G), HEX.parseHex(Y_G)));
  }

  @Test
  void theMessageIsTheDocumentedPreimageHashed() {
    byte[] ys = VoucherDeclarationMessage.sha256(HEX.parseHex(Y_G + Y_2G));
    byte[] bs = VoucherDeclarationMessage.sha256(HEX.parseHex(B_3G + Y_G));
    String preimage = HEX.formatHex("imani-redemption-v1".getBytes(StandardCharsets.UTF_8))
        + HEX.formatHex(VOUCHER_ID.getBytes(StandardCharsets.UTF_8))
        + "000000000000000a" + HEX.formatHex(ys) + HEX.formatHex(bs);

    assertThat(HEX.formatHex(vector()))
        .isEqualTo(HEX.formatHex(VoucherDeclarationMessage.sha256(HEX.parseHex(preimage))))
        .isEqualTo(PINNED_MSG);
  }

  static final String PINNED_MSG = "8bff22174bebb7542c9282a325b24a8121eb51fc1db0375e0a143905a66643b0";

  @Test
  void inputOrderDoesNotMatterButOutputOrderDoes() {
    byte[] sortedIn = VoucherDeclarationMessage.of(VOUCHER_ID, 10L,
        List.of(HEX.parseHex(Y_G), HEX.parseHex(Y_2G)), List.of(HEX.parseHex(B_3G), HEX.parseHex(Y_G)));
    byte[] swappedOut = VoucherDeclarationMessage.of(VOUCHER_ID, 10L,
        List.of(HEX.parseHex(Y_2G), HEX.parseHex(Y_G)), List.of(HEX.parseHex(Y_G), HEX.parseHex(B_3G)));
    assertThat(sortedIn).isEqualTo(vector());
    assertThat(swappedOut).isNotEqualTo(vector());
  }

  @Test
  void aSignatureByTheKeyVerifiesAndAnyOtherDoesNot() throws Exception {
    byte[] key = HEX.parseHex("00".repeat(31) + "02");
    String pub = HEX.formatHex(Schnorr.genPubKey(key));
    String sig = HEX.formatHex(Schnorr.sign(vector(), key));
    String other = HEX.formatHex(Schnorr.genPubKey(HEX.parseHex("00".repeat(31) + "03")));

    assertThat(pub).isEqualTo(Y_2G.substring(2));
    assertThat(VoucherDeclarationMessage.verify(vector(), pub, sig)).isTrue();
    assertThat(VoucherDeclarationMessage.verify(vector(), pub.toUpperCase(), sig.toUpperCase())).isTrue();
    assertThat(VoucherDeclarationMessage.verify(vector(), other, sig)).isFalse();
    assertThat(VoucherDeclarationMessage.verify(vector(), pub, "00".repeat(64))).isFalse();
    assertThat(VoucherDeclarationMessage.verify(vector(), "zz", sig)).isFalse();
  }
}

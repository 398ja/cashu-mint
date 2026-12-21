package xyz.tcheeric.cashu.mint.rest.voucher;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import xyz.tcheeric.cashu.crypto.BDHKEUtils;
import xyz.tcheeric.cashu.crypto.Schnorr;
import xyz.tcheeric.cashu.mint.proto.voucher.VoucherDeclarationMessage;

/**
 * cashu-mint#610 (R1 of #540): the stall's own wallet declares the redemption of its own coupon
 * with a BIP-340 signature by the blob's {@code issuerId}, in place of a gateway redeemer token.
 * Tests 1-5 of the design's §9, against the real {@code POST /v1/swap} and Postgres, in enforce.
 */
@TestPropertySource(properties = {
    "cashu.mint.voucher.redemption-cap=enforce",
    "cashu.mint.voucher.issuer-binding=enforce",
    "cashu.mint.voucher.trusted-signers=" + VoucherRedemptionFixtures.ISSUER_PUB_X,
    "cashu.mint.voucher.redeemer-tokens=it-610-gateway-token",
})
class VoucherIssuerSignedDeclarationIT extends VoucherRedemptionFixtures {

  /** The stall's Nostr key (the scalar 2), so its x-only key is the blob's issuerId. */
  static final byte[] STALL_KEY = HexFormat.of().parseHex("00".repeat(31) + "02");
  static final byte[] OTHER_KEY = HexFormat.of().parseHex("00".repeat(31) + "03");

  @Override
  String redeemerToken() {
    return "it-610-gateway-token";
  }

  static String xOnly(byte[] key) {
    return HexFormat.of().formatHex(Schnorr.genPubKey(key));
  }

  /** The signature over this exact swap, as the wallet builds it. */
  static String sign(byte[] key, String voucherId, long sats, List<Map<String, Object>> inputs,
                     List<Map<String, Object>> outputs) {
    List<byte[]> ys = new ArrayList<>();
    for (Map<String, Object> input : inputs) {
      ys.add(BDHKEUtils.hashToCurve((String) input.get("secret")));
    }
    List<byte[]> bs = new ArrayList<>();
    for (Map<String, Object> output : outputs) {
      bs.add(HexFormat.of().parseHex((String) output.get("B_")));
    }
    return HexFormat.of().formatHex(Schnorr.sign(VoucherDeclarationMessage.of(voucherId, sats, ys, bs), key));
  }

  ResponseEntity<String> declared(String voucherId, long sats, List<Map<String, Object>> inputs,
                                  List<Map<String, Object>> outputs, String declarant, String sig)
      throws Exception {
    HttpHeaders headers = redemptionHeaders(voucherId + ":" + sats, null);
    headers.add("X-Cashu-Voucher-Declarant", declarant);
    headers.add("X-Cashu-Voucher-Declaration-Sig", sig);
    return post("/v1/swap", swapBody(inputs, outputs), headers);
  }

  ResponseEntity<String> stallRedeems(String voucherId, long sats, List<Map<String, Object>> inputs)
      throws Exception {
    int[] amounts = inputs.stream().mapToInt(p -> (Integer) p.get("amount")).toArray();
    List<Map<String, Object>> outputs = outputs(amounts);
    return declared(voucherId, sats, inputs, outputs, xOnly(STALL_KEY),
        sign(STALL_KEY, voucherId, sats, inputs, outputs));
  }

  // 1. -------------------------------------------------------------------------------------
  @Test
  void anIssuerSignedDeclarationIsAcceptedAndCounted() throws Exception {
    String voucherId = UUID.randomUUID().toString();
    String blob = signedBlobHex(voucherId, xOnly(STALL_KEY));

    ResponseEntity<String> burn = stallRedeems(voucherId, 6, voucherProofs(blob, 4, 2));

    assertThat(burn.getStatusCode().is2xxSuccessful()).as("body=%s", burn.getBody()).isTrue();
    assertThat(burn.getHeaders().getFirst("X-Cashu-Voucher-Redemption-Receipt")).isNotBlank();
    assertThat(redeemed(voucherId)).isEqualTo(6L);
  }

  // 2. -------------------------------------------------------------------------------------
  @Test
  void anotherKeyCannotDeclareAgainstTheStallsCoupon() throws Exception {
    String voucherId = UUID.randomUUID().toString();
    String blob = signedBlobHex(voucherId, xOnly(STALL_KEY));

    // A griefer signing with its own key, naming itself.
    List<Map<String, Object>> in1 = voucherProofs(blob, 8, 2);
    List<Map<String, Object>> out1 = outputs(8, 2);
    ResponseEntity<String> own = declared(voucherId, 10, in1, out1, xOnly(OTHER_KEY),
        sign(OTHER_KEY, voucherId, 10, in1, out1));
    // A griefer naming the stall but signing with its own key.
    List<Map<String, Object>> in2 = voucherProofs(blob, 8, 2);
    List<Map<String, Object>> out2 = outputs(8, 2);
    ResponseEntity<String> forged = declared(voucherId, 10, in2, out2, xOnly(STALL_KEY),
        sign(OTHER_KEY, voucherId, 10, in2, out2));

    assertThat(own.getStatusCode().value()).as("body=%s", own.getBody()).isEqualTo(401);
    assertThat(forged.getStatusCode().value()).as("body=%s", forged.getBody()).isEqualTo(401);
    assertThat(redeemed(voucherId)).as("griefing consumed no cap").isZero();
    assertThat(stallRedeems(voucherId, 10, voucherProofs(blob, 8, 2)).getStatusCode().is2xxSuccessful())
        .as("the real issuer still redeems the whole coupon").isTrue();
  }

  // 3. -------------------------------------------------------------------------------------
  @Test
  void aSignatureReplayedOntoAnotherSwapIsRefused() throws Exception {
    String voucherId = UUID.randomUUID().toString();
    String blob = signedBlobHex(voucherId, xOnly(STALL_KEY));
    List<Map<String, Object>> inputs = voucherProofs(blob, 4);
    List<Map<String, Object>> outputs = outputs(4);
    String sig = sign(STALL_KEY, voucherId, 4, inputs, outputs);

    ResponseEntity<String> otherInputs = declared(voucherId, 4, voucherProofs(blob, 4), outputs,
        xOnly(STALL_KEY), sig);
    ResponseEntity<String> otherOutputs = declared(voucherId, 4, inputs, outputs(4), xOnly(STALL_KEY), sig);
    ResponseEntity<String> otherSats = declared(voucherId, 3, inputs, outputs, xOnly(STALL_KEY), sig);

    for (ResponseEntity<String> replay : List.of(otherInputs, otherOutputs, otherSats)) {
      assertThat(replay.getStatusCode().value()).as("body=%s", replay.getBody()).isEqualTo(401);
    }
    assertThat(redeemed(voucherId)).isZero();
    assertThat(declared(voucherId, 4, inputs, outputs, xOnly(STALL_KEY), sig).getStatusCode().is2xxSuccessful())
        .as("the signature is good for the swap it was made for").isTrue();
  }

  // 4. -------------------------------------------------------------------------------------
  /**
   * R3ReviewForgeryPocTest.c1 on the wallet path: the stall's own wallet redeems its coupon, then
   * is paid three relabelled copies of the same blob and declares each one as its own redemption.
   * Every copy is past the issued sats and gets 90025, with nothing signed.
   */
  @Test
  void relabelledCopiesDeclaredByTheStallAreRefusedAfterTheCap() throws Exception {
    String voucherId = UUID.randomUUID().toString();
    String blob = signedBlobHex(voucherId, xOnly(STALL_KEY));

    ResponseEntity<String> honest = stallRedeems(voucherId, 10, voucherProofs(blob, 8, 2));
    assertThat(honest.getStatusCode().is2xxSuccessful()).as("body=%s", honest.getBody()).isTrue();

    for (int round = 0; round < 3; round++) {
      long signedBefore = blindSignatureJpaRepository.count();
      ResponseEntity<String> relabel = stallRedeems(voucherId, 10, voucherProofs(blob, 8, 2));
      assertThat(relabel.getStatusCode().is4xxClientError()).as("round %d body=%s", round, relabel.getBody())
          .isTrue();
      assertThat(relabel.getBody()).contains("\"code\":90025");
      assertThat(blindSignatureJpaRepository.count()).isEqualTo(signedBefore);
    }
    assertThat(redeemed(voucherId)).isEqualTo(CAP_SATS);
  }

  // 5. -------------------------------------------------------------------------------------
  @Test
  void aDeclaredSwapMixingTwoVoucherIdsIsRefused() throws Exception {
    String v = UUID.randomUUID().toString();
    String w = UUID.randomUUID().toString();
    List<Map<String, Object>> inputs = new ArrayList<>(voucherProofs(signedBlobHex(v, xOnly(STALL_KEY)), 4));
    inputs.addAll(voucherProofs(signedBlobHex(w, xOnly(STALL_KEY)), 4));
    List<Map<String, Object>> outputs = outputs(4, 4);

    ResponseEntity<String> mixed = declared(v, 4, inputs, outputs, xOnly(STALL_KEY),
        sign(STALL_KEY, v, 4, inputs, outputs));

    assertThat(mixed.getStatusCode().is2xxSuccessful()).as("body=%s", mixed.getBody()).isFalse();
    assertThat(mixed.getBody()).contains("another voucher");
    assertThat(redeemed(v)).isZero();
    assertThat(redeemed(w)).isZero();
  }
}

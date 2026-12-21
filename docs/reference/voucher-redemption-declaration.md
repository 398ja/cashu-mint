# Issuer-signed voucher redemption declaration (cashu-mint#610)

A stall's own wallet declares the redemption of a coupon **it issued** on the `POST /v1/swap`
that takes the coupon. It's the alternative to the gateways' bearer redeemer token
(`X-Cashu-Voucher-Redeemer`, see [integrate-a-voucher-redeemer](../how-to/integrate-a-voucher-redeemer.md)).
Both feed the same redemption ledger and cap (#540/#541), under the same `redemption-cap` mode.

## Headers

```
X-Cashu-Voucher-Redemption:      <voucher_id>:<credited_sats>      (unchanged from #541)
X-Cashu-Voucher-Declarant:       <issuer x-only pubkey, 64 hex chars>
X-Cashu-Voucher-Declaration-Sig: <BIP-340 signature, 128 hex chars>
```

When a trusted redeemer token is also present, the token path is used and the signature is ignored.

## Signing message, byte for byte

```
msg = SHA-256(
        UTF-8("imani-redemption-v1")          19 bytes, no length prefix
     || UTF-8(voucher_id)                     exactly the id as sent in X-Cashu-Voucher-Redemption
                                              (same case), no length prefix
     || u64 big-endian(credited_sats)         8 bytes
     || SHA-256(Y_1 || ... || Y_n)            32 bytes. Y_i = hash_to_curve(secret_i) (NUT-00), 33-byte
                                              compressed, sorted ascending by unsigned bytes
                                              (equivalently by lowercase hex)
     || SHA-256(B_1 || ... || B_m)            32 bytes. Each output's B_, 33-byte compressed, in the
                                              order of the request's "outputs" array
)
sig = BIP-340 Schnorr signature over the 32-byte msg (msg is the message, no further hashing),
      by the private key whose x-only public key is the inputs' blob issuerId
```

The voucher id needs no length prefix, because everything after it is fixed-length (8 + 32 + 32 bytes).

### Test vector

| field | value |
|---|---|
| voucher_id | `0b6d4f0e-7a8c-4c2e-9d0a-5f3e2b1c4d6e` |
| credited_sats | `10` |
| input Ys (as given, unsorted) | `02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5`, `0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798` |
| outputs B_ (request order) | `02f9308a019258c31049344f85f89d5229b531c845836f99b08601f113bce036f9`, `0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798` |
| SHA-256(sorted Ys) | `f79b1f58098df82a19c3bbb53339999264e77386375a1ffdb05d681af3b261af` |
| SHA-256(B_s) | `35e5a382be5906d33477a63fe148d87afd58f09bdd03779b9d74683a0f850f8c` |
| msg | `8bff22174bebb7542c9282a325b24a8121eb51fc1db0375e0a143905a66643b0` |

This is pinned by `VoucherDeclarationMessageTest`.

## What the mint accepts

The mint accepts the declaration only when all of these hold:

1. Every input is a readable voucher naming the declared voucher id. A swap mixing voucher ids is refused.
2. Every input's blob `issuerId` equals the declarant (hex, case-insensitive).
3. The signature verifies over the message for **this** swap's inputs, outputs, voucher id and sats.
   So it can't be replayed onto another swap.
4. `credited_sats` is at most the sum of the inputs' amounts.

| failure | `enforce` | `log` |
|---|---|---|
| malformed declarant/sig, foreign key, bad or replayed sig | 401 (`clear_auth_failed`), swap refused, nothing signed | swap proceeds, declaration ignored |
| mixed ids, too many sats | 400 `voucher_not_accepted` (90025) | ignored |
| over the coupon's cap | 400 `voucher_not_accepted` (90025) | accepted, `voucher_overspend` alert |

Every bad-signature case increments `cashu_mint_voucher_declaration_sig_invalid_total`. A verified
issuer signature increments `cashu_mint_voucher_declared_total{redeemer="wallet"}`, and a trusted
token increments `{redeemer="gateway"}`.

NUT-19 replay of an identical body is answered from the response cache before any of this runs, as
it is for token declarations. The in-flight claim, hold and give-back semantics are unchanged.

## Not yet covered

- **Release:** `POST` release of a wallet declaration (`VoucherRedemptionReleaseController`) still
  needs a redeemer token. In the ledger, a wallet declaration is attributed to
  `sha256("imani-wallet-declarant:" || lowercase declarant)`, which no token digest can equal.
- **Delegated terminals:** declarants chained to the issuer by a terminal credential are phase 2
  of #610.
- **Enforce without gateways:** `redemption-cap=enforce` still requires at least one
  `cashu.mint.voucher.redeemer-tokens` entry at startup, as before.

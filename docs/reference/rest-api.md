# REST API Reference
This reference lists the public endpoints exposed by `cashu-mint-rest`. All routes are rooted at `/v1`. Administrative APIs are published from the separate `cashu-mint-admin` project.

## Keys

### `GET /v1/keys`
Return the public keys of every currently-active keyset, per NUT-01. No parameters.

Example:
```http
GET /v1/keys HTTP/1.1
```
Sample response:
```json
{
  "keysets": [
    {
      "id": "00e3372e61d05605",
      "unit": "sat",
      "keys": { "1": "0275…", "2": "03ab…" }
    }
  ]
}
```

### `GET /v1/keys/keyset/{keyset_id}`
Return the public keys for a specific keyset id. Also served at
`GET /v1/keys/{keyset_id}`. Works for archived keysets too, so a wallet holding
older tokens can still fetch the keys that signed them.
- `keyset_id` (path) – keyset identifier.

Example:
```http
GET /v1/keys/keyset/abc123 HTTP/1.1
```
Sample response:
```json
{
  "keysets": [
    {
      "id": "abc123",
      "unit": "sat",
      "keys": { "1": "0275…", "2": "03ab…" }
    }
  ]
}
```

### `GET /v1/keysets`
List active keysets (with their `active` flag). No parameters.

Example:
```http
GET /v1/keysets HTTP/1.1
```
Sample response:
```json
{
  "keysets": [
    { "id": "abc123", "unit": "sat", "active": true }
  ]
}
```

## Swap

### `POST /v1/swap`
Swap tokens within a mint. The mint id is inferred from the input proofs' keyset ids.

Body (abridged):
```json
{
  "inputs": [ { /* proof */ } ],
  "outputs": [ { /* blinded message */ } ]
}
```

Returns a standard NUT-03 swap response or `400` when inputs are missing/empty.

An unlocked voucher input may be carried by reference (cashu-voucher#64): its secret's `data`
is `SHA256(D)` and the request carries the document `D` in an optional `vouchers` map,
`{ "<hex SHA256(D)>": "<hex D>" }`, on `POST /v1/swap` and `POST /v1/melt`. The mint checks
the voucher's terms (expiry, issuer signature and binding, redemption cap) on `D`, while the
BDHKE signature and the spent-proof state stay keyed on the wire secret. Documents no input
references are ignored. A missing document or a malformed map is refused with
`voucher_document_invalid` (90032). The mint stores nothing new. The map is bounded at more than
2 MiB of hex refused before decoding, 64 KiB per document, 1 MiB decoded in total and no more
entries than inputs. The NUT-19 fingerprint does
not cover the map: every referenced document is already pinned by the hash inside its input.

This route is a NUT-19 cached endpoint. Replaying the identical request (same inputs in any
order, same outputs in the same order) within the advertised `ttl` returns the original
response instead of `outputs_already_signed`. A request that differs in any input or output is
processed as a new swap. See [what NUT-19 may claim](../explanations/mint-info-advertisement.md#what-nut-19-may-claim).

## Mint quotes

### `POST /v1/mint/quote/{method}`
Create a mint quote for a payment method (for example `bolt11`).
- `method` (path) – payment method name (case-insensitive).
- Body: `{ "amount": 1000, "unit": "sat", "pubkey": "02f9…36f9" }`. `unit` and `pubkey` are optional.

`pubkey` locks the quote under [NUT-20](https://github.com/cashubtc/nuts/blob/main/20.md): a
33-byte compressed secp256k1 key, hex-encoded. The response echoes it, and the mint then issues
only against a mint request signed by the matching private key. Anything that is not a
compressed curve point is refused with `20009` before any invoice is raised, and that includes
an explicit empty string: only an absent `pubkey` asks for an unlocked quote. The key is stored
and echoed in lowercase hex. A mint running without durable quote storage
(`cashu.mint.jpa.enabled=false`) cannot keep the key, so it refuses a locked quote with `20009`
rather than echo a lock it would never enforce. Without `pubkey` the quote is unlocked, and
anyone who learns its id can mint it once it is paid.

### `GET /v1/mint/quote/{method}/{quote_id}`
Check mint quote status.
- `method` (path) – payment method.
- `quote_id` (path) – quote identifier returned from the POST.

Answers for regular quotes only. A voucher quote id returns `404` with code `90007`
(`quote_not_found`), as does an id the mint does not know: see
[voucher quotes have their own status route](#voucher-quotes-have-their-own-status-route).

The response carries the NUT-04 fields:

| Field | Meaning |
|---|---|
| `amount` | What may be minted against the quote. |
| `state` | `UNPAID`, `PAID` or `ISSUED`. A quote whose issuance ledger row exists reads `ISSUED` even while its lifecycle row still says `ISSUING`. |
| `amount_paid` | What the payment entitles the payer to mint: `amount` once `PAID` or `ISSUED`, else `0`. |
| `amount_issued` | What has been minted: `amount` once `ISSUED`, else `0`. |
| `updated_at` | Unix seconds of the quote's last change in `amount_paid` or `amount_issued`. For a quote reported `ISSUED` from its issuance ledger row, the time that row was written. Never decreases. |
| `expiry` | Absolute Unix timestamp until which the request can be paid, or `0` when the payment gateway sets no deadline. An expired quote reports a timestamp in the past, never `0`. |

### `POST /v1/mint/quote/voucher/{method}`
Create a voucher mint quote that charges a percentage fee (see `voucher.quote.fee-percent`).
`amount` in the response is the face value; the invoice in `request` charges only the fee.

Takes the same body as the regular route. `unit` selects the gateway and defaults to `sat` when
absent or blank. `pubkey` follows the same rules and `20009` refusals, and is echoed in
the response. Lock every voucher quote: a funded voucher quote is worth
its whole face value to whoever mints it, while its id travels through gateway responses and logs
(cashu-mint#529).

### `GET /v1/mint/quote/voucher/{method}/{quote_id}`
Check voucher mint quote status. Same fields as the regular route, all describing the face value,
plus one:

| Field | Meaning |
|---|---|
| `charged_amount` | What the quote's invoice charges: the voucher fee, not its face value. Present in every state. |

Both status routes echo the quote's NUT-20 `pubkey`, or `null` when the quote is unlocked.

`amount_paid` is the face value once the quote is paid, not the fee, because NUT-04 requires
`amount_issued` never to exceed `amount_paid` and mints `amount_paid - amount_issued`
(cashu-mint#499). Wallets that do not know `charged_amount` ignore it.
A regular quote id returns `404` with code `90018` (`voucher_quote_not_found`).

### Voucher quotes have their own status route

A voucher quote's invoice charges a fee while its `amount` is the face value. On the regular
route, `state=ISSUED, amount=1000` would be indistinguishable from a regular quote whose payer
paid 1000, so anything using that route to confirm a payment could be satisfied by paying a tenth
of it (cashu-mint#494). Neither route answers for the other's quotes. Clients that create voucher
quotes must poll `GET /v1/mint/quote/voucher/{method}/{quote_id}`, and should compare
`charged_amount`, never `amount_paid`, with what they expected to be charged.

## Mint tokens

### `POST /v1/mint/{method}`
Mint tokens after paying a quote.
- `method` (path) – payment method.
- Body fields:
  - `quote` – required.
  - `outputs` – required; each output must include its keyset `id` so the controller can infer the mint id.
  - `signature` – required when the quote was locked with a `pubkey`: the BIP-340 signature over
    the SHA-256 of the NUT-20 `Cashu_MintQuoteSig_v1` message for the quote id and outputs.

Returns `400` when the quote id or outputs are missing; `404` when the mint or quote cannot be resolved.
A locked quote, regular or voucher, answers a missing or invalid `signature` with `400` and code
`20008`, and stays mintable by its key holder.

## Melt quotes

### `POST /v1/melt/quote/{method}`
Request a melt quote for a payment method.
- `method` (path) – payment method.
- Body: `{ "amount": 1000, "unit": "sat" }`.

### `GET /v1/melt/quote/{method}/{quote_id}`
Check melt quote status.

## Melt tokens

### `POST /v1/melt/{method}`
Melt tokens using a paid quote. The mint id is inferred from the input proofs.
- `method` (path) – payment method.
- Body fields:
  - `quote_id` – required.
  - `inputs` – required list of proofs that includes `keyset_id`.

Returns `400` for missing fields; `404` when the mint or quote cannot be resolved.

## Mint info

### `GET /v1/info`
Return NUT-06 mint information plus legacy helper fields (`units`, `mint_methods`, `melt_methods`). No parameters.

## Token state checks

### `POST /v1/checkstate`
Return the token state (`UNSPENT`/`PENDING`/`SPENT`) for each requested `Y`, merging results
across active and archived mints.
- Body: `{ "Ys": [ "02ab…" ] }`.
- The `states` array always has the same length as `Ys` and preserves its order (NUT-07). A `Y`
  no mint knows returns `UNSPENT` rather than being omitted.
- `witness` carries the serialized NUT-10 witness that spent the proof, when there is one.
- Precedence across mints is `SPENT` > `PENDING` > `UNSPENT`.

## Restore signatures

### `POST /v1/restore`
Restore previously generated blind signatures (NUT-09) using the shared `SignatureVaultService`.
- Body: `{ "blinded_messages": [ { "B_": "…" } ] }`.

## Vouchers (voucher profile)

Voucher endpoints are available when the `voucher` Spring profile is active and `voucher.enabled=true`.

### `POST /v1/vouchers`
Issue a voucher (gift card) signed by the mint's issuer key.
- Body: `issuerId`, `unit`, `amount`, optional `expiresInDays`, `memo`.

### `GET /v1/vouchers/{voucherId}/provenance`
Return what the voucher was issued against: its face value and unit, the original
token amount, the issuance ratio, and its lifecycle state. `404` when the voucher
is unknown.

Sample response:
```json
{
  "voucherId": "v-abc123",
  "faceValue": 1000,
  "unit": "sat",
  "originalTokenAmount": 950,
  "issuanceRatio": 0.95,
  "lifecycleState": "ISSUED"
}
```

## Support console (admin)

### `GET /admin/reconciliation/vouchers/by-voucher/{voucherId}`

Everything the mint knows about one voucher, for the support console (imani-support-agent ADR 0021).
HTTP Basic as ADMIN or the `cashu.mint.reconciliation.username` reader; the reconciliation writer gets
`403`. GET only. The id is matched on `voucher_quote.voucher_id`, then, for quotes without one (before
`V20261119_002`), on `quote_id`.

```json
{
  "voucher_id": "...", "matched_on": "voucher_id", "read_at": "2026-12-01T15:00:00Z",
  "quote": { "quote_id": "...", "voucher_type": "...", "unit": "sat", "face_value": 1000,
             "charged_amount": 100, "fee": 0, "lifecycle_state": "ISSUED", "created_at": "...", "updated_at": "..." },
  "funding": { "funding_id": "...", "provider": "phoenixd", "payment_reference": "...", "amount": 100, "unit": "sat", "created_at": "..." },
  "issuance": { "issuance_id": "...", "issued_at": "..." },
  "redemption": { "cap_sats": 100, "redeemed_sats": 40, "overspent": false, "updated_at": "..." },
  "claims": [ { "sats": 40, "state": "CLAIMED", "created_at": "...", "updated_at": "..." } ],
  "write_offs": [ { "action": "WRITE_OFF", "actor": "npub...", "reason": "...", "at": "..." } ]
}
```

`funding`, `issuance` and `redemption` may be `null`; `claims` and `write_offs` may be `[]`. Never a
token, outputs, signatures, customer id, request hash or idempotency key. `404 {"error":"not_found"}`
for an unknown id, `400 {"error":"bad_voucher_id"}` unless the id is 1 to 64 printable non-space
ASCII characters. Some malformed ids (an encoded `/`, `;` or `%`) are refused earlier by the servlet
firewall, with a `400` whose body is not JSON. A UUID is matched case-insensitively, on the quote and in the redemption ledger alike. A voucher known
only to the redemption ledger (signed outside the mint's quote flow) answers `matched_on: "redemption"`
with `quote`, `funding` and `issuance` `null`. `issuance.issuance_id` is the voucher id itself.

## WebSocket Subscriptions (NUT-17)

### `ws://localhost:7777/v1/ws`
JSON-RPC 2.0 WebSocket endpoint for real-time state change notifications.

**Supported subscription kinds:**
- `proof_state` — Notifies when proofs transition between UNSPENT, PENDING, and SPENT. Filter ids
  are the Ys as hex and match in either case; each notification carries the Y as the subscriber
  wrote it. An id that is not a curve point gets no notification.
- `bolt11_mint_quote`: notifies when mint quotes change state (UNPAID -> PAID -> ISSUED). The
  payload is exactly what `GET /v1/mint/quote/bolt11/{quote_id}` returns, NUT-04 accounting fields
  included. A voucher quote id or an unknown id gets no notification, just as that route refuses
  them (cashu-mint#500).
- `bolt11_melt_quote` — Notifies when melt quotes change state (UNPAID -> PENDING -> PAID).

**Subscribe:**
```json
{
  "jsonrpc": "2.0",
  "id": "sub-1",
  "method": "subscribe",
  "params": {
    "kind": "proof_state",
    "filters": [{"ids": ["y-value-1", "y-value-2"]}]
  }
}
```

**Unsubscribe:**
```json
{
  "jsonrpc": "2.0",
  "id": "unsub-1",
  "method": "unsubscribe",
  "params": { "subId": "proof_state-abc123" }
}
```

**Configuration:**
- `cashu.websocket.enabled` (default: `true`) — enable/disable the endpoint.
- `cashu.websocket.allowed-origins` (default: `*`) — restrict in production.

See the [WebSocket client tutorial](../tutorials/websocket-client-example.md) for a complete walkthrough.

## Errors

All error responses use the following JSON shape:

```json
{
  "code": "error_code_here",
  "message": "Human-readable description"
}
```

| HTTP Status | When |
|-------------|------|
| 400 | Validation errors, invalid input |
| 402 | Invoice not paid (Lightning payment required) |
| 404 | Resource not found (mint, keyset, quote) |
| 500 | Internal server error |

For the complete list of error codes, causes, and resolutions, see the [Error codes reference](error-codes.md).

## See Also

- [Error codes reference](error-codes.md)
- [Supported NUTs](nuts.md)
- [Glossary](glossary.md)

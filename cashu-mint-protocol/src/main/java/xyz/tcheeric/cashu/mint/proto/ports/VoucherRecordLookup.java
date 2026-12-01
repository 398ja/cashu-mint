package xyz.tcheeric.cashu.mint.proto.ports;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

/**
 * Everything the mint knows about one voucher, found by the issuance id the customer reads from their
 * wallet (imani-support-agent ADR 0021). Read-only.
 *
 * <p>The wire shape is the "66. cashu-mint" section of imani-support-agent
 * {@code docs/console/record-search-contracts.md}: snake_case, ISO-8601 UTC times, money as integers.
 * Never a token, outputs, blinded message, signature, customer id, request hash or idempotency key.
 */
public interface VoucherRecordLookup {

    /**
     * Where the id was found: {@code voucher_id}, {@code quote_id} for quotes older than V20261119_002, or
     * {@code redemption} when no quote knows it and only the redemption ledger does (quote, funding and
     * issuance are then null).
     */
    enum MatchedOn {
        VOUCHER_ID("voucher_id"), QUOTE_ID("quote_id"), REDEMPTION("redemption");

        private final String wireName;

        MatchedOn(String wireName) {
            this.wireName = wireName;
        }

        @JsonValue
        public String wireName() {
            return wireName;
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record VoucherRecord(String voucherId, MatchedOn matchedOn, Instant readAt, Quote quote, Funding funding,
                         Issuance issuance, Redemption redemption, List<Claim> claims, List<WriteOffEntry> writeOffs) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Quote(String quoteId, String voucherType, String unit, long faceValue, long chargedAmount, long fee,
                 String lifecycleState, Instant createdAt, Instant updatedAt) {
    }

    /** {@code provider} is the customer payment's provider, else the funding source; the reference likewise. */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Funding(String fundingId, String provider, String paymentReference, long amount, String unit,
                   Instant createdAt) {
    }

    /**
     * When the quote was issued. {@code issuanceId} echoes the voucher id answered for: the issuance id is
     * the UUID inside the signed voucher secret, the same id, and {@code voucher_issuance.issuance_id}
     * was dropped in V20260601_005. It is not a separate identifier.
     */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Issuance(String issuanceId, Instant issuedAt) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Redemption(Long capSats, long redeemedSats, boolean overspent, Instant updatedAt) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Claim(long sats, String state, Instant createdAt, Instant updatedAt) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record WriteOffEntry(String action, String actor, String reason, Instant at) {
    }

    /** The record for {@code voucherId}, or empty when no quote matches. */
    Optional<VoucherRecord> find(String voucherId);
}

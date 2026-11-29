package xyz.tcheeric.cashu.mint.proto.ports;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Do the voucher numbers add up (imani-support-agent ADR 0018). Read-only.
 *
 * <p>The invariant is that every ISSUED voucher quote has a funding row in its own unit for exactly
 * what the customer was CHARGED. The face value is reported as information only: it is the token
 * amount, which differs from the charge by the issuance ratio. Totals are per unit, never summed
 * across units. Nothing that names a customer or merchant: quote ids, units, amounts, states, times,
 * and for stuck quotes the payment provider and its payment reference (ADR 0019), which the console
 * shows to super admins only.
 */
public interface VoucherReconciliation {

    record UnitTotals(String unit, long issuedCount, long faceValue, long charged, long funded,
                      long difference, long mismatched) {
    }

    /**
     * An ISSUED quote whose funding is missing ({@code no_funding}), in another unit ({@code unit_mismatch}),
     * of another amount than charged ({@code amount_mismatch}), or also backing another ISSUED quote
     * ({@code shared_funding}). The first that applies, in that order.
     */
    record Finding(String quoteId, String unit, long faceValue, long charged, Long funded, String fundingUnit,
                   String problem, Instant updatedAt) {
    }

    /**
     * A quote resting in {@code UNFUNDED}, {@code FUNDED} or {@code ISSUING} past the threshold.
     * {@code provider} is the customer payment's provider or, for merchant funding, the funding source;
     * {@code paymentRef} the provider's event id, the merchant debit id or the IOU id. Both null with no funding.
     */
    record Stuck(String quoteId, String unit, long faceValue, long charged, long fee, String voucherType,
                 String state, Instant createdAt, Instant updatedAt, String provider, String paymentRef) {
    }

    /** Every stuck quote (not only the capped list), counted per state, unit and UTC day of its last update. */
    record StuckGroup(String state, String unit, String day, long count, long charged) {
    }

    /** A quote whose most recent write-off log entry is a write-off, so it is FAILED by an operator (ADR 0019). */
    record WrittenOff(String quoteId, String unit, long faceValue, long charged, Instant updatedAt,
                      Instant writtenOffAt, String actor, String reason) {
    }

    record Purge(Instant purgedAt, long rowsPurged, long audRowsPurged, long durationMs) {
    }

    record Answer(Instant readAt, long stuckAfterSeconds, List<UnitTotals> totals,
                  long orphanCount, long mismatchCount, List<Finding> findings, boolean findingsTruncated,
                  long stuckCount, List<Stuck> stuck, boolean stuckTruncated, List<StuckGroup> stuckGroups,
                  long writtenOffCount, List<WrittenOff> writtenOff, boolean writtenOffTruncated,
                  long writeOffMinAgeSeconds, List<Purge> purges) {
    }

    Answer read(Duration stuckAfter, int limit);
}

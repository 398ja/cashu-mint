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
 * across units. Nothing identifying: quote ids, units, amounts, states and times only.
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

    record Stuck(String quoteId, String unit, long faceValue, long charged, String state, Instant updatedAt) {
    }

    record Purge(Instant purgedAt, long rowsPurged, long audRowsPurged, long durationMs) {
    }

    record Answer(Instant readAt, long stuckAfterSeconds, List<UnitTotals> totals,
                  long orphanCount, long mismatchCount, List<Finding> findings, boolean findingsTruncated,
                  long stuckCount, List<Stuck> stuck, boolean stuckTruncated, List<Purge> purges) {
    }

    Answer read(Duration stuckAfter, int limit);
}

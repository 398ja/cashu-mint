package xyz.tcheeric.cashu.mint.proto.ports;

import java.time.Instant;

/**
 * An operator ends, or restores, the obligation to issue a voucher the customer paid for and never
 * claimed (imani-support-agent ADR 0019). No money moves: the quote changes between {@code FUNDED} and
 * {@code FAILED}, and each change is logged with who, why and the amount.
 */
public interface VoucherWriteOff {

    sealed interface Outcome {
    }

    /** Done; {@code state} is the quote's state now. */
    record Done(String quoteId, String state, Instant at) implements Outcome {
    }

    record NotFound() implements Outcome {
    }

    /**
     * Not in a state this action applies to. {@code reason} is {@code not_eligible} with the current
     * state, or {@code too_recent} with the first instant it can be written off.
     */
    record Refused(String reason, String state, Instant eligibleAt) implements Outcome {
    }

    /** The amount the operator confirmed is not what the quote charged. */
    record AmountMismatch(long charged) implements Outcome {
    }

    /** {@code FUNDED → FAILED}, if the quote is FUNDED, older than the minimum age and charged {@code expectedCharged}. */
    Outcome writeOff(String quoteId, String actor, String reason, long expectedCharged);

    /** {@code FAILED → FUNDED}, only if the quote's latest log entry is a write-off. */
    Outcome reinstate(String quoteId, String actor, String reason, long expectedCharged);
}

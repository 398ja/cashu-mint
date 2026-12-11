package xyz.tcheeric.cashu.mint.admin.adapter.out.outbox;

import xyz.tcheeric.cashu.mint.admin.domain.MintId;

/**
 * A mint's stored {@code cashu.denominations} cannot back a keyset, so no keyset is derived from it.
 * The operator fixes it by sending a corrected list with {@code PUT /admin/lifecycle/mints/{id}}.
 */
public class InvalidDenominationsConfigurationException extends OutboxMessageHandlingException {

    public static final String CODE = "invalid_denominations_configuration";

    public InvalidDenominationsConfigurationException(final MintId mintId, final IllegalArgumentException cause) {
        super("[" + CODE + "] mint " + mintId.asString() + " has an invalid cashu.denominations ("
            + cause.getMessage() + "); no keyset was derived. Fix it with PUT /admin/lifecycle/mints/"
            + mintId.asString() + " and a corrected \"cashu.denominations\" list of distinct powers of two"
            + " (each at most 2^30), then retry", cause);
    }
}

package xyz.tcheeric.cashu.mint.admin.domain;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The configuration keys an operator may change on an existing mint through a configuration update.
 *
 * <p>Only keys that are read when a keyset is derived belong here, because a change to them takes
 * effect solely through the audited provisioning or key rotation path (ADR-0009), never on a keyset
 * that already signs. {@code cashu.unit} is deliberately absent: a mint's unit is fixed at creation.
 */
public final class UpdatableConfigurationKeys {

    public static final String INPUT_FEE_PPK = "cashu.input_fee_ppk";

    private static final Set<String> ALLOWED = Set.of(Denominations.CONFIG_KEY, INPUT_FEE_PPK);

    private UpdatableConfigurationKeys() {
    }

    /**
     * @throws IllegalArgumentException when a key is not updatable or a value is malformed
     */
    public static void requireUpdatable(final Map<String, String> changes) {
        requireKnownKeys(changes.keySet());
        requireWellFormedValues(changes);
    }

    /**
     * @throws IllegalArgumentException when any key is not updatable
     */
    public static void requireKnownKeys(final Set<String> keys) {
        final Set<String> refused = new TreeSet<>(keys);
        refused.removeAll(ALLOWED);
        if (!refused.isEmpty()) {
            throw new IllegalArgumentException("configuration keys " + refused
                + " cannot be updated on an existing mint; updatable keys are " + new TreeSet<>(ALLOWED));
        }
    }

    private static void requireWellFormedValues(final Map<String, String> changes) {
        final String denominations = changes.get(Denominations.CONFIG_KEY);
        if (denominations != null) {
            Denominations.parse(denominations);
        }
        final String fee = changes.get(INPUT_FEE_PPK);
        if (fee != null) {
            requireNonNegativeInteger(fee);
        }
    }

    private static void requireNonNegativeInteger(final String fee) {
        try {
            if (Integer.parseInt(fee.trim()) >= 0) {
                return;
            }
        } catch (final NumberFormatException ignored) {
            // reported below with the offending value
        }
        throw new IllegalArgumentException(INPUT_FEE_PPK + " must be a non-negative integer, but is " + fee);
    }
}

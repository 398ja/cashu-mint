package xyz.tcheeric.cashu.mint.admin.domain;

import java.util.Arrays;
import java.util.List;

/**
 * The amounts a mint's keyset signs, as configured under {@code cashu.denominations}.
 *
 * <p>Wallets split every amount into powers of two (NUT-00), so a keyset must hold one key per
 * power of two it serves. A value that is not a power of two (a typo such as {@code 4016} for
 * {@code 4096}) yields a keyset that cannot sign the amounts wallets ask for, and every swap that
 * needs the missing key fails. Such a list is refused here, before any key is derived.
 */
public final class Denominations {

    /** The configuration parameter that holds the list. */
    public static final String CONFIG_KEY = "cashu.denominations";

    private final List<Integer> amounts;

    private Denominations(final List<Integer> amounts) {
        this.amounts = amounts;
    }

    /**
     * @param commaSeparated e.g. {@code "1,2,4,8"}
     * @return the parsed denominations
     * @throws IllegalArgumentException when the list is empty, unparsable, has duplicates, or
     *                                  holds a value that is not a positive power of two
     */
    public static Denominations parse(final String commaSeparated) {
        if (commaSeparated == null || commaSeparated.isBlank()) {
            throw new IllegalArgumentException("cashu.denominations must not be blank");
        }
        final List<Integer> amounts = Arrays.stream(commaSeparated.split(","))
            .map(String::trim)
            .filter(token -> !token.isEmpty())
            .map(Denominations::parseAmount)
            .toList();
        requireDistinct(amounts);
        return new Denominations(amounts);
    }

    /** @return the amounts in the order they were configured */
    public List<Integer> amounts() {
        return amounts;
    }

    private static Integer parseAmount(final String token) {
        final int amount;
        try {
            amount = Integer.parseInt(token);
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException("cashu.denominations holds a non-integer value: " + token, e);
        }
        if (!isPositivePowerOfTwo(amount)) {
            throw new IllegalArgumentException(
                "cashu.denominations must hold powers of two only, but holds " + amount);
        }
        return amount;
    }

    private static boolean isPositivePowerOfTwo(final int amount) {
        return amount > 0 && Integer.bitCount(amount) == 1;
    }

    private static void requireDistinct(final List<Integer> amounts) {
        if (amounts.isEmpty()) {
            throw new IllegalArgumentException("cashu.denominations must not be empty");
        }
        if (amounts.stream().distinct().count() != amounts.size()) {
            throw new IllegalArgumentException("cashu.denominations must not repeat a value");
        }
    }
}

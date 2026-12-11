package xyz.tcheeric.cashu.mint.admin.domain;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DenominationsTest {

    @Test
    // Ensures a list of distinct powers of two parses in its configured order, whitespace ignored.
    void parsesDistinctPowersOfTwo() {
        assertEquals(List.of(1, 2, 4, 4096), Denominations.parse(" 1, 2,4 ,4096").amounts());
    }

    @Test
    // Ensures a value that is not a power of two (the 4016-for-4096 typo) is refused.
    void refusesAValueThatIsNotAPowerOfTwo() {
        assertThrows(IllegalArgumentException.class, () -> Denominations.parse("1,2,2048,4016"));
    }

    @Test
    // Ensures zero and negative values are refused.
    void refusesZeroAndNegativeValues() {
        assertThrows(IllegalArgumentException.class, () -> Denominations.parse("0,1"));
        assertThrows(IllegalArgumentException.class, () -> Denominations.parse("-2,1"));
    }

    @Test
    // Ensures a repeated value is refused.
    void refusesARepeatedValue() {
        assertThrows(IllegalArgumentException.class, () -> Denominations.parse("1,2,2"));
    }

    @Test
    // Ensures blank, empty and non-integer lists are refused.
    void refusesBlankEmptyAndNonIntegerLists() {
        assertThrows(IllegalArgumentException.class, () -> Denominations.parse(" "));
        assertThrows(IllegalArgumentException.class, () -> Denominations.parse(",,"));
        assertThrows(IllegalArgumentException.class, () -> Denominations.parse("1,two"));
    }
}

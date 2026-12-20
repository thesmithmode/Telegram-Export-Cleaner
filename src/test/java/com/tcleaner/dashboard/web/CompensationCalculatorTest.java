package com.tcleaner.dashboard.web;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CompensationCalculatorTest {
    private static final long DAY = 86400;
    @Test
    void examplesAndSingleRounding() {
        for (int[] example : new int[][] {{100, 33}, {320, 107}, {1100, 367}}) {
            assertEquals(example[1], CompensationCalculator.calculate(0, 5 * DAY,
                    List.of(new CompensationCalculator.Interval(0, 5 * DAY, example[0]))));
        }
        assertEquals(43, CompensationCalculator.calculate(0, 2 * DAY,
                List.of(new CompensationCalculator.Interval(0, 2 * DAY, 320))));
        assertEquals(5, CompensationCalculator.calculate(0, DAY / 4,
                List.of(new CompensationCalculator.Interval(0, DAY / 4, 320))));
        assertEquals(263, CompensationCalculator.calculate(0, 5 * DAY, List.of(
                new CompensationCalculator.Interval(0, 2 * DAY, 320),
                new CompensationCalculator.Interval(2 * DAY, 5 * DAY, 1100))));
        assertEquals(189, CompensationCalculator.calculate(0, 4 * DAY, List.of(
                new CompensationCalculator.Interval(0, 2 * DAY, 320),
                new CompensationCalculator.Interval(2 * DAY, 4 * DAY, 1100))));
    }
    @Test
    void clipsIntervalsAndRejectsInvalidInput() {
        assertEquals(43, CompensationCalculator.calculate(DAY, 3 * DAY,
                List.of(new CompensationCalculator.Interval(0, 4 * DAY, 320))));
        assertEquals(0, CompensationCalculator.calculate(0, DAY,
                List.of(new CompensationCalculator.Interval(DAY, 2 * DAY, 320))));
        assertThrows(IllegalArgumentException.class, () -> CompensationCalculator.calculate(1, 1, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new CompensationCalculator.Interval(0, 1, -1));
        assertThrows(IllegalArgumentException.class, () -> new CompensationCalculator.Interval(1, 1, 0));
    }
}

package com.societix.treasury.domain;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

/** SOC-100 part 2B: the lines of a manual adjustment. */
class JournalLineTest {

    @Test
    void aLineIsEitherADebitOrACredit() {
        assertThatCode(() -> debit(1)).doesNotThrowAnyException();
        assertThatCode(() -> credit(1)).doesNotThrowAnyException();
        for (long[] amounts : new long[][] {{0, 0}, {5, 5}, {-5, 0}, {0, -5}, {5, -5}}) {
            assertThatThrownBy(() -> new JournalLine("1000", amounts[0], amounts[1], null))
                    .isInstanceOf(AccountingPeriodRequestException.class);
        }
    }

    @Test
    void totalsMustBeEqualEvenWhenTheyExceedALong() {
        assertThatCode(() -> JournalLine.requireBalanced(List.of(debit(300), credit(100), credit(200))))
                .doesNotThrowAnyException();
        long max = Long.MAX_VALUE;
        assertThatCode(() -> JournalLine.requireBalanced(List.of(debit(max), debit(max), credit(max), credit(max))))
                .doesNotThrowAnyException();
        for (List<JournalLine> invalid : List.of(
                List.<JournalLine>of(), List.of(debit(1)), List.of(debit(2), credit(1)), List.of(debit(1), debit(1)),
                List.of(debit(max), debit(max), debit(2), credit(1), credit(max), credit(max)))) {
            assertThatThrownBy(() -> JournalLine.requireBalanced(invalid))
                    .isInstanceOf(AccountingPeriodRequestException.class);
        }
    }

    private static JournalLine debit(long amount) {
        return new JournalLine("5000", amount, 0, null);
    }

    private static JournalLine credit(long amount) {
        return new JournalLine("1000", 0, amount, null);
    }
}

package com.societix.treasury.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class BankAccountTest {

    @Test
    void signatoryPeriodIncludesStartAndExcludesEnd() {
        var signatory = new BankAccount.Signatory(
                null, LocalDate.parse("2027-02-01"), LocalDate.parse("2027-03-01"), "scheduled", "replaced");

        assertThat(signatory.inEffectOn(LocalDate.parse("2027-01-31"))).isFalse();
        assertThat(signatory.inEffectOn(LocalDate.parse("2027-02-01"))).isTrue();
        assertThat(signatory.inEffectOn(LocalDate.parse("2027-02-28"))).isTrue();
        assertThat(signatory.inEffectOn(LocalDate.parse("2027-03-01"))).isFalse();
    }
}

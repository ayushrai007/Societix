package com.societix.migration.source;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class MinorUnitsTest {

    @Test
    void convertsExactlyAndRejectsMoreThanTwoDecimals() {
        assertThat(MinorUnits.parse("-1500.50")).contains(-150_050L);
        assertThat(MinorUnits.parse("7")).contains(700L);
        assertThat(MinorUnits.parse("0.1")).contains(10L);
        assertThat(MinorUnits.parse("10.500")).as("trailing zeros are not extra precision").contains(1_050L);
        assertThat(MinorUnits.parse("10.005")).isEmpty();
        assertThat(MinorUnits.parse("1e3")).isEmpty();
        assertThat(MinorUnits.parse("1,500")).isEmpty();
        assertThat(MinorUnits.parse("")).isEmpty();
        assertThat(MinorUnits.parse("99999999999999999999")).isEmpty();
        assertThat(MinorUnits.parseGrouped("1,50,000.00")).contains(15_000_000L);
        assertThat(MinorUnits.parseGrouped("1,5,0")).isEmpty();
    }
}

package com.cityhospital.billing.web;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class AmountInWordsTest {

    @Test
    void indianNumberingInWords() {
        assertThat(AmountInWords.rupees(new BigDecimal("12500.50")))
                .isEqualTo("Rupees Twelve Thousand Five Hundred and Paise Fifty Only");
        assertThat(AmountInWords.rupees(new BigDecimal("1234567.00")))
                .isEqualTo("Rupees Twelve Lakh Thirty Four Thousand Five Hundred Sixty Seven Only");
        assertThat(AmountInWords.rupees(new BigDecimal("250000000.05")))
                .isEqualTo("Rupees Twenty Five Crore and Paise Five Only");
        assertThat(AmountInWords.rupees(new BigDecimal("0.99"))).isEqualTo("Rupees Zero and Paise Ninety Nine Only");
    }

    @Test
    void indianDigitGrouping() {
        assertThat(AmountInWords.grouped(new BigDecimal("1234567.5"))).isEqualTo("12,34,567.50");
        assertThat(AmountInWords.grouped(new BigDecimal("999"))).isEqualTo("999.00");
        assertThat(AmountInWords.grouped(new BigDecimal("-12154.5"))).isEqualTo("-12,154.50");
        assertThat(AmountInWords.grouped(new BigDecimal("100000"))).isEqualTo("1,00,000.00");
    }
}

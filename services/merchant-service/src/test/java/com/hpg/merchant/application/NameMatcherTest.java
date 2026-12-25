package com.hpg.merchant.application;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class NameMatcherTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "City Hospital Pvt Ltd | CITY HOSPITAL PRIVATE LIMITED | true",
            "City Hospital Pvt. Ltd. | city hospital | true",
            "The Apollo Clinic | APOLLO CLINIC | true",
            "Sri Sai Multispeciality Hospital | SRI SAI MULTISPECIALITY HOSPITALS | false",
            "Rao & Sons Diagnostics | RAO AND SONS DIAGNOSTICS | true",
            "City Hospital Pvt Ltd | RAMESH KUMAR | false",
            "City Hospital Pvt Ltd | CITY CLINIC PVT LTD | false",
            "Pvt Ltd | PRIVATE LIMITED | false"
    })
    void comparesNamesLikeABankNameCheck(String a, String b, boolean expected) {
        assertThat(NameMatcher.matches(a, b)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Sri Sai Super Speciality Multispeciality Hospital | SRI SAI SUPER SPECIALITY MULTISPECIALITY HOSPITALS | true"
    })
    void longNamesTolerateOneDifferentWord(String a, String b, boolean expected) {
        assertThat(NameMatcher.matches(a, b)).isEqualTo(expected);
    }
}

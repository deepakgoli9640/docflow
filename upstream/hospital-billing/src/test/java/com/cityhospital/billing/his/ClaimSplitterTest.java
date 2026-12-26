package com.cityhospital.billing.his;

import com.cityhospital.billing.his.ClaimSplitter.Line;
import com.cityhospital.billing.his.ClaimSplitter.Split;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ClaimSplitterTest {

    /** One day in a private room (5,000/day) on a policy with a 3,500/day limit and 10% co-pay. */
    static final List<Line> PRIVATE_ROOM_STAY = List.of(
            line("ADMIN", 1, "200"), line("ADMIN", 1, "300"),
            line("ROOM", 1, "5000"), line("NURSING", 1, "1000"),
            line("OT", 1, "13500"), line("PHARMACY", 1, "4000"), line("LAB", 1, "350"),
            line("CONSUMABLE", 1, "1200"), line("CONSULTATION", 2, "1000"));

    @Test
    void roomAboveTheLimitCutsTheRoomAndTheChargesThatScaleWithIt() {
        Split s = ClaimSplitter.split(PRIVATE_ROOM_STAY, new BigDecimal("3500"), BigDecimal.TEN, new BigDecimal("40000"));

        assertThat(s.gross()).isEqualByComparingTo("27550");
        assertThat(s.ratio()).isEqualByComparingTo("0.7");
        assertThat(s.nonPayable()).isEqualByComparingTo("1700");          // registration, admission file, consumables
        assertThat(s.lines().get(2).admissible()).isEqualByComparingTo("3500");   // room at the limit
        assertThat(s.lines().get(4).admissible()).isEqualByComparingTo("9450");   // OT x 0.7
        assertThat(s.lines().get(5).admissible()).isEqualByComparingTo("4000");   // pharmacy: never cut
        assertThat(s.lines().get(6).admissible()).isEqualByComparingTo("350");     // diagnostics: never cut
        assertThat(s.proportionateCut()).isEqualByComparingTo("6450");
        assertThat(s.admissible()).isEqualByComparingTo("19400");
        assertThat(s.copay()).isEqualByComparingTo("1940");
        assertThat(s.payerAmount()).isEqualByComparingTo("17460");
        assertThat(s.patientAmount()).isEqualByComparingTo("10090");
        assertThat(s.payerAmount().add(s.patientAmount())).isEqualByComparingTo(s.gross());
    }

    @Test
    void thePayerNeverPaysMoreThanItApproved() {
        Split s = ClaimSplitter.split(PRIVATE_ROOM_STAY, null, BigDecimal.ZERO, new BigDecimal("15000"));
        assertThat(s.proportionateCut()).isEqualByComparingTo("0");       // no room limit
        assertThat(s.admissible()).isEqualByComparingTo("25850");
        assertThat(s.payerAmount()).isEqualByComparingTo("15000");
        assertThat(s.overLimit()).isEqualByComparingTo("10850");
        assertThat(s.patientAmount()).isEqualByComparingTo("12550");
    }

    @Test
    void nothingApprovedMeansThePatientPaysAll() {
        Split s = ClaimSplitter.split(PRIVATE_ROOM_STAY, new BigDecimal("3500"), BigDecimal.TEN, BigDecimal.ZERO);
        assertThat(s.payerAmount()).isEqualByComparingTo("0");
        assertThat(s.patientAmount()).isEqualByComparingTo("27550");
    }

    @Test
    void aRoomWithinTheLimitIsNotCut() {
        Split s = ClaimSplitter.split(List.of(line("ROOM", 2, "3000"), line("OT", 1, "10000")), new BigDecimal("3500"),
                BigDecimal.ZERO, new BigDecimal("100000"));
        assertThat(s.ratio()).isEqualByComparingTo("1");
        assertThat(s.payerAmount()).isEqualByComparingTo("16000");
    }

    private static Line line(String category, int qty, String rate) {
        BigDecimal r = new BigDecimal(rate);
        return new Line(category, BigDecimal.valueOf(qty), r, r.multiply(BigDecimal.valueOf(qty)));
    }
}

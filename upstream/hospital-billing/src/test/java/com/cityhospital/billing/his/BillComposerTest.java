package com.cityhospital.billing.his;

import com.cityhospital.billing.his.Model.BillLine;
import com.cityhospital.billing.his.Model.Charge;
import com.cityhospital.billing.his.Model.Discount;
import com.cityhospital.billing.his.Model.PackageDef;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class BillComposerTest {

    static final LocalDate D1 = LocalDate.of(2026, 3, 2);
    static final PackageDef LAP_APPX = new PackageDef("PKG-LAP-APPX", "Laparoscopic appendectomy", "General Surgery",
            Set.of("ROOM", "NURSING", "OT", "CONSULTATION", "LAB", "PHARMACY", "CONSUMABLE"), 3, new BigDecimal("8000"), true);
    static final Map<String, BigDecimal> GST = Map.of("COSM-LASER", new BigDecimal("18"));
    long ids;

    @Test
    void aPackageAbsorbsWhatItIncludesAndTheRestIsBilledOnTop() {
        List<Charge> charges = new ArrayList<>();
        for (int day = 0; day < 4; day++) {                       // a 4-day stay on a 3-day package
            charges.add(charge("ROOM-RENT", "ROOM", "5500", D1.plusDays(day)));
            charges.add(charge("NURSING", "NURSING", "1000", D1.plusDays(day)));
        }
        charges.add(charge("REG-FEE", "ADMIN", "200", D1));
        charges.add(charge("OT-MINOR", "OT", "13500", D1));
        charges.add(charge("PHARMACY", "PHARMACY", "6000", D1));
        charges.add(charge("PHARMACY", "PHARMACY", "4000", D1.plusDays(1)));   // 2,000 above the 8,000 limit
        charges.add(charge("IMPLANT", "CONSUMABLE", "15000", D1));           // implants are never in a package
        charges.add(charge("RAD-USG-ABD", "RADIOLOGY", "1500", D1));         // radiology is not in this package

        List<BillLine> lines = BillComposer.compose(charges, LAP_APPX, new BigDecimal("95000"), D1, "PRIVATE", GST, List.of());

        assertThat(lines.getFirst().category()).isEqualTo("PACKAGE");
        assertThat(billed(lines, "ROOM-RENT")).isEqualByComparingTo("5500");        // the 4th day only
        assertThat(billed(lines, "NURSING")).isEqualByComparingTo("1000");
        assertThat(billed(lines, "OT-MINOR")).isEqualByComparingTo("0");
        assertThat(billed(lines, "PHARMACY")).isEqualByComparingTo("2000");
        assertThat(billed(lines, "IMPLANT")).isEqualByComparingTo("15000");
        assertThat(billed(lines, "RAD-USG-ABD")).isEqualByComparingTo("1500");
        assertThat(billed(lines, "REG-FEE")).isEqualByComparingTo("200");
        // GST only on the room day that is billed (5,500 > 5,000): 2.5% CGST + 2.5% SGST
        assertThat(lines.stream().filter(l -> "TAX".equals(l.category())).map(BillLine::amount))
                .containsExactly(new BigDecimal("137.50"), new BigDecimal("137.50"));
        assertThat(BillComposer.total(lines)).isEqualByComparingTo("120475");
        assertThat(lines).filteredOn(l -> "ROOM-RENT".equals(l.serviceCode()) && l.amount().signum() > 0)
                .singleElement().extracting(BillLine::remark).asString().contains("beyond the package");
    }

    @Test
    void gstIsChargedOnExpensiveRoomsAndCosmeticWorkOnly() {
        List<Charge> charges = List.of(charge("ROOM-RENT", "ROOM", "5000", D1), charge("CONS-DERM", "CONSULTATION", "900", D1),
                charge("COSM-LASER", "PROCEDURE", "6000", D1));
        List<BillLine> lines = BillComposer.compose(charges, null, null, null, "PRIVATE", GST, List.of());
        // a room at exactly 5,000 is exempt; the laser session pays 18% (9% + 9%)
        assertThat(lines.stream().filter(l -> "TAX".equals(l.category())).map(BillLine::amount))
                .containsExactly(new BigDecimal("540.00"), new BigDecimal("540.00"));
        List<BillLine> icu = BillComposer.compose(List.of(charge("ROOM-RENT", "ROOM", "12000", D1)), null, null, null,
                "ICU", GST, List.of());
        assertThat(icu).noneMatch(l -> "TAX".equals(l.category()));
    }

    @Test
    void approvedDiscountsSkipRoomRentAndTax() {
        List<Charge> charges = List.of(charge("ROOM-RENT", "ROOM", "5500", D1), charge("LAB-CBC", "LAB", "350", D1),
                charge("CONS-GM", "CONSULTATION", "800", D1), charge("PHARMACY", "PHARMACY", "2850", D1));
        Discount tenPct = discount("BILL", "PERCENT", "10");
        Discount labFlat = discount("LAB", "AMOUNT", "500");          // more than the lab bill: capped at 350
        List<BillLine> lines = BillComposer.compose(charges, null, null, null, "PRIVATE", GST, List.of(tenPct, labFlat));
        List<BigDecimal> off = lines.stream().filter(l -> "DISCOUNT".equals(l.category())).map(BillLine::amount).toList();
        assertThat(off).containsExactly(new BigDecimal("-400.00"), new BigDecimal("-350"));  // 10% of 4,000
        assertThat(BillComposer.total(lines)).isEqualByComparingTo("9025");   // 9,500 + 275 GST - 750
    }

    private Charge charge(String code, String category, String amount, LocalDate date) {
        BigDecimal a = new BigDecimal(amount);
        return new Charge(++ids, null, code, category, code, BigDecimal.ONE, a, a, date, "MANUAL", "t", Instant.EPOCH,
                null, null);
    }

    private static Discount discount(String scope, String kind, String value) {
        return new Discount(UUID.randomUUID(), null, scope, kind, new BigDecimal(value), "STAFF", "x", "APPROVED", "billing",
                Instant.EPOCH, "manager", Instant.EPOCH, null);
    }

    private static BigDecimal billed(List<BillLine> lines, String code) {
        return lines.stream().filter(l -> code.equals(l.serviceCode())).map(BillLine::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}

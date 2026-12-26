package com.cityhospital.billing.his;

import com.cityhospital.billing.his.Model.BillLine;
import com.cityhospital.billing.his.Model.Charge;
import com.cityhospital.billing.his.Model.Discount;
import com.cityhospital.billing.his.Model.PackageDef;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Turns the charges posted on a visit or admission into the lines of its bill, in three steps (pure arithmetic):
 * <ol>
 * <li><b>Package</b>: one line at the package price; charges it includes are shown at zero ("In package").
 * Room and nursing are included for the package's days only, pharmacy and consumables up to its cap, implants
 * never. The rest is billed on top, with the reason.</li>
 * <li><b>GST</b>: healthcare is exempt, except room rent above 5,000/day outside ICU (5%) and services with
 * their own rate (cosmetic procedures, 18%). Shown as CGST and SGST halves (an intra-state supply).</li>
 * <li><b>Discounts</b> (approved ones only): on the bill or one category. Room rent, packages and tax are not
 * discountable (room rent carries GST; a package price is already negotiated).</li>
 * </ol>
 */
public final class BillComposer {

    public static final BigDecimal ROOM_GST_THRESHOLD = new BigDecimal("5000");
    public static final BigDecimal ROOM_GST_RATE = new BigDecimal("5");
    static final Set<String> NOT_DISCOUNTABLE = Set.of("ROOM", "TAX", "PACKAGE", "DISCOUNT");

    private BillComposer() {
    }

    public static List<BillLine> compose(List<Charge> charges, PackageDef pkg, BigDecimal packagePrice,
            LocalDate packageDate, String roomCategory, Map<String, BigDecimal> gstRates, List<Discount> approved) {
        List<BillLine> lines = new ArrayList<>();
        if (pkg != null) {
            lines.add(new BillLine(null, pkg.code(), "PACKAGE", "Package: " + pkg.name() + " ("
                    + (roomCategory == null ? "" : roomCategory.replace('_', '-').toLowerCase()) + ", "
                    + pkg.stayDays() + " day" + (pkg.stayDays() == 1 ? "" : "s") + ")", packageDate, BigDecimal.ONE,
                    packagePrice, packagePrice, null));
        }
        Map<String, List<LocalDate>> stayDates = new HashMap<>();
        BigDecimal pharmacyUsed = BigDecimal.ZERO;
        for (Charge c : charges) {
            BigDecimal billed = c.amount();
            String remark = null;
            if (pkg != null) {
                boolean included = pkg.includes().contains(c.category()) && !"IMPLANT".equals(c.serviceCode());
                if (!included) {
                    remark = "Not in package";
                } else if ("ROOM".equals(c.category()) || "NURSING".equals(c.category())) {
                    List<LocalDate> dates = stayDates.computeIfAbsent(c.serviceCode(), k -> new ArrayList<>());
                    if (!dates.contains(c.serviceDate())) {
                        dates.add(c.serviceDate());
                    }
                    if (dates.indexOf(c.serviceDate()) < pkg.stayDays()) {
                        billed = BigDecimal.ZERO;
                        remark = "In package";
                    } else {
                        remark = "Stay beyond the package's " + pkg.stayDays() + " day(s)";
                    }
                } else if ("PHARMACY".equals(c.category()) || "CONSUMABLE".equals(c.category())) {
                    BigDecimal left = pkg.pharmacyCap().subtract(pharmacyUsed).max(BigDecimal.ZERO);
                    BigDecimal inside = c.amount().min(left);
                    pharmacyUsed = pharmacyUsed.add(inside);
                    billed = c.amount().subtract(inside);
                    remark = billed.signum() == 0 ? "In package" : inside.signum() == 0
                            ? "Above the package's pharmacy limit" : "Partly above the package's pharmacy limit";
                } else {
                    billed = BigDecimal.ZERO;
                    remark = "In package";
                }
            }
            lines.add(new BillLine(c.id(), c.serviceCode(), c.category(), c.description(), c.serviceDate(), c.quantity(),
                    c.unitRate(), billed, remark));
        }
        // GST on what is actually billed
        List<BillLine> taxes = new ArrayList<>();
        for (BillLine l : lines) {
            if (l.amount().signum() <= 0) {
                continue;
            }
            BigDecimal rate = "ROOM".equals(l.category()) && !"ICU".equals(roomCategory)
                    && l.unitRate().compareTo(ROOM_GST_THRESHOLD) > 0 ? ROOM_GST_RATE
                    : gstRates.getOrDefault(l.serviceCode(), BigDecimal.ZERO);
            if (rate.signum() > 0) {
                BigDecimal half = rate.divide(BigDecimal.valueOf(2), 2, RoundingMode.UNNECESSARY);
                BigDecimal tax = l.amount().multiply(half).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
                String pct = half.stripTrailingZeros().toPlainString() + "%";
                for (String part : List.of("CGST", "SGST")) {
                    taxes.add(new BillLine(null, "GST", "TAX", part + " " + pct + " on " + l.description(),
                            l.serviceDate(), BigDecimal.ONE, tax, tax, "Taxable value " + l.amount().setScale(2)));
                }
            }
        }
        lines.addAll(taxes);
        // Approved discounts
        List<BillLine> discounts = new ArrayList<>();
        for (Discount d : approved) {
            BigDecimal base = lines.stream().filter(l -> l.amount().signum() > 0)
                    .filter(l -> !NOT_DISCOUNTABLE.contains(l.category()))
                    .filter(l -> "BILL".equals(d.scope()) || d.scope().equals(l.category()))
                    .map(BillLine::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal off = "PERCENT".equals(d.kind())
                    ? base.multiply(d.value()).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP)
                    : d.value().min(base);
            if (off.signum() > 0) {
                String what = "PERCENT".equals(d.kind()) ? d.value().stripTrailingZeros().toPlainString() + "% " : "";
                discounts.add(new BillLine(null, "DISCOUNT", "DISCOUNT", "Discount " + what + "on "
                        + ("BILL".equals(d.scope()) ? "the bill" : d.scope().toLowerCase()) + " ("
                        + d.reasonType().replace('_', ' ').toLowerCase() + ")", null, BigDecimal.ONE, off.negate(),
                        off.negate(), "Approved by " + d.decidedBy()));
            }
        }
        lines.addAll(discounts);
        return lines;
    }

    public static BigDecimal total(List<BillLine> lines) {
        return lines.stream().map(BillLine::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}

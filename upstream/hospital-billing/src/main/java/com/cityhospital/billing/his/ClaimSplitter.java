package com.cityhospital.billing.his;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Splits a bill between the payer (insurer or employer) and the patient, following the rules most Indian health
 * policies use. Pure arithmetic, no database: easy to test and to explain.
 * <ol>
 * <li><b>Non-payables</b>: registration, admission file and consumables (gloves, masks...) are never paid by the
 * policy. The patient pays them.</li>
 * <li><b>Room-rent limit and proportionate deduction</b>: if the patient chose a room above the policy's per-day
 * limit, the insurer pays the room only up to the limit, and pays the charges that scale with the room (doctor
 * visits, nursing, procedures, operation theatre) in the same proportion. Pharmacy, consumables and diagnostics
 * are not cut (they cost the same in any room).</li>
 * <li><b>Co-pay</b>: the patient's agreed percentage of what is admissible.</li>
 * <li><b>Cap</b>: the payer pays at most what it approved (pre-authorisation) or its credit limit, and never more
 * than the sum insured. The patient pays the rest.</li>
 * </ol>
 */
public final class ClaimSplitter {

    /** Never paid by the policy. */
    public static final Set<String> NON_PAYABLE = Set.of("ADMIN", "CONSUMABLE");
    /** Cut in proportion when the room is above the limit. */
    public static final Set<String> PROPORTIONATE = Set.of("ROOM", "NURSING", "CONSULTATION", "PROCEDURE", "OT");

    private ClaimSplitter() {
    }

    public record Line(String category, BigDecimal quantity, BigDecimal unitRate, BigDecimal amount) {
    }

    public record LineResult(BigDecimal admissible, String remark) {
    }

    public record Split(BigDecimal gross, BigDecimal nonPayable, BigDecimal proportionateCut, BigDecimal admissible,
            BigDecimal copay, BigDecimal overLimit, BigDecimal payerAmount, BigDecimal patientAmount,
            BigDecimal ratio, List<LineResult> lines) {
    }

    /**
     * @param roomRentLimit per-day limit, or null for none
     * @param copayPct      0-100
     * @param cap           the most the payer will pay (approved amount or credit limit; never above the sum insured)
     */
    public static Split split(List<Line> lines, BigDecimal roomRentLimit, BigDecimal copayPct, BigDecimal cap) {
        BigDecimal roomRate = lines.stream().filter(l -> "ROOM".equals(l.category())).map(Line::unitRate)
                .max(BigDecimal::compareTo).orElse(null);
        BigDecimal ratio = BigDecimal.ONE;
        if (roomRentLimit != null && roomRate != null && roomRate.compareTo(roomRentLimit) > 0) {
            ratio = roomRentLimit.divide(roomRate, 6, RoundingMode.HALF_UP);
        }
        BigDecimal gross = BigDecimal.ZERO;
        BigDecimal nonPayable = BigDecimal.ZERO;
        BigDecimal cut = BigDecimal.ZERO;
        BigDecimal admissible = BigDecimal.ZERO;
        List<LineResult> out = new ArrayList<>();
        for (Line l : lines) {
            gross = gross.add(l.amount());
            BigDecimal ok;
            String remark = null;
            if ("DISCOUNT".equals(l.category())) {
                ok = BigDecimal.ZERO;          // the hospital's concession to the patient; the payer's share is unchanged
            } else if (NON_PAYABLE.contains(l.category())) {
                ok = BigDecimal.ZERO;
                nonPayable = nonPayable.add(l.amount());
                remark = "Not payable under the policy";
            } else if (ratio.compareTo(BigDecimal.ONE) < 0 && "ROOM".equals(l.category())) {
                ok = roomRentLimit.multiply(l.quantity()).setScale(2, RoundingMode.HALF_UP).min(l.amount());
                remark = "Room above the limit of " + roomRentLimit.setScale(2) + "/day";
            } else if (ratio.compareTo(BigDecimal.ONE) < 0 && PROPORTIONATE.contains(l.category())) {
                ok = l.amount().multiply(ratio).setScale(2, RoundingMode.HALF_UP);
                remark = "Proportionate deduction (" + ratio.multiply(BigDecimal.valueOf(100))
                        .setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + "% payable)";
            } else {
                ok = l.amount();
            }
            if (!NON_PAYABLE.contains(l.category()) && !"DISCOUNT".equals(l.category())) {
                cut = cut.add(l.amount().subtract(ok));
            }
            admissible = admissible.add(ok);
            out.add(new LineResult(ok, remark));
        }
        BigDecimal copay = admissible.multiply(copayPct).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
        BigDecimal afterCopay = admissible.subtract(copay);
        BigDecimal payer = afterCopay.min(cap.max(BigDecimal.ZERO)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal overLimit = afterCopay.subtract(payer);
        return new Split(gross, nonPayable, cut, admissible, copay, overLimit, payer, gross.subtract(payer), ratio, out);
    }
}

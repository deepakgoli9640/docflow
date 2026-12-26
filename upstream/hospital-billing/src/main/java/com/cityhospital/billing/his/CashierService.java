package com.cityhospital.billing.his;

import com.cityhospital.billing.config.BillingProperties;
import com.cityhospital.billing.his.Model.Shift;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.UUID;

/**
 * The cash counter's day: a cashier opens a shift with a float, every counter receipt or refund voucher goes into
 * that shift, and at the end the cashier counts the drawer note by note and declares card and UPI totals from the
 * terminal's settlement slip. The system figure is not shown before declaring ("blind close"), so the count is
 * honest; the difference is the variance. A manager or finance, never the cashier, verifies the shift and records
 * where the cash went (bank deposit or handover).
 */
@Service
public class CashierService {

    /** Notes and coins counted at close, largest first. */
    public static final List<Integer> NOTES = List.of(500, 200, 100, 50, 20, 10);
    /** A variance larger than this (either way) must be explained by the cashier. */
    public static final BigDecimal EXPLAIN_ABOVE = new BigDecimal("100");

    private final ShiftRepository shifts;
    private final HisRepository his;
    private final BillingProperties properties;
    private final Clock clock;

    public CashierService(ShiftRepository shifts, HisRepository his, BillingProperties properties, Clock clock) {
        this.shifts = shifts;
        this.his = his;
        this.properties = properties;
        this.clock = clock;
    }

    @Transactional
    public Shift open(String cashier, String counter, BigDecimal openingFloat) {
        if (shifts.openShift(cashier).isPresent()) {
            throw new HisException("You already have an open shift. Close it before opening another.");
        }
        if (counter == null || counter.isBlank()) {
            throw new HisException("Say which counter you are at.");
        }
        BigDecimal f = openingFloat == null ? BigDecimal.ZERO : openingFloat;
        if (f.signum() < 0 || f.scale() > 2) {
            throw new HisException("The opening float is an amount of zero or more.");
        }
        Instant now = clock.instant();
        Shift s = new Shift(UUID.randomUUID(), "SFT-" + LocalDate.ofInstant(now, properties.zone()).getYear() + "-"
                + String.format("%06d", his.next("shift_seq")), cashier, counter.trim(), f, now, "OPEN", null, null, null,
                null, null, null, null, null, null, null, null, null, null, null);
        shifts.open(s);
        return s;
    }

    /** What the drawer should hold now: the float, plus cash taken, minus cash paid out; card and UPI likewise. */
    public Map<String, BigDecimal> expected(Shift s) {
        Map<String, BigDecimal> m = new LinkedHashMap<>();
        m.put("CASH", s.openingFloat().add(shifts.net(s.id(), "CASH")));
        m.put("CARD", shifts.net(s.id(), "CARD"));
        m.put("UPI", shifts.net(s.id(), "UPI"));
        return m;
    }

    /**
     * Blind close. {@code notes} is the count of each note in {@link #NOTES} order; coins are entered as an amount.
     * The shift row is locked FOR UPDATE, so a receipt being written into it right now finishes first (it holds
     * FOR SHARE) and is counted; no receipt can join the shift after it is closed.
     */
    @Transactional
    public Shift close(String shiftNo, String by, List<Integer> notes, BigDecimal coins, BigDecimal card,
            BigDecimal upi, String remarks) {
        Shift s = shifts.lock(shiftNo).orElseThrow(() -> new HisException("No such shift " + shiftNo));
        if (!s.isOpen()) {
            throw new HisException(shiftNo + " is already closed.");
        }
        if (!s.cashier().equals(by)) {
            throw new HisException("Only " + s.cashier() + " can close their own shift (they count the drawer).");
        }
        if (notes == null || notes.size() != NOTES.size() || notes.stream().anyMatch(n -> n == null || n < 0)) {
            throw new HisException("Enter how many of each note you counted (0 if none).");
        }
        BigDecimal cash = coins == null ? BigDecimal.ZERO : coins;
        StringJoiner denom = new StringJoiner(", ");
        for (int i = 0; i < NOTES.size(); i++) {
            cash = cash.add(BigDecimal.valueOf((long) NOTES.get(i) * notes.get(i)));
            if (notes.get(i) > 0) {
                denom.add(NOTES.get(i) + " x " + notes.get(i));
            }
        }
        if (coins != null && coins.signum() > 0) {
            denom.add("coins " + coins.setScale(2));
        }
        BigDecimal cardAmt = nonNegative(card, "card total");
        BigDecimal upiAmt = nonNegative(upi, "UPI total");
        Map<String, BigDecimal> exp = expected(s);
        BigDecimal variance = cash.add(cardAmt).add(upiAmt).subtract(exp.get("CASH")).subtract(exp.get("CARD"))
                .subtract(exp.get("UPI"));
        if (variance.abs().compareTo(EXPLAIN_ABOVE) > 0 && (remarks == null || remarks.isBlank())) {
            // Refused without saying the system figure: the count stays blind. The cashier recounts or explains.
            throw new HisException("Your count differs from the system by more than " + EXPLAIN_ABOVE.toPlainString()
                    + " INR. Recount the drawer, or explain the difference in the remarks.");
        }
        shifts.close(s.id(), denom.length() == 0 ? "none" : denom.toString(), cash.setScale(2), cardAmt, upiAmt,
                exp.get("CASH"), exp.get("CARD"), exp.get("UPI"), blankToNull(remarks), clock.instant());
        return shifts.byNo(shiftNo).orElseThrow();
    }

    /** A manager or finance checks the closed shift and records where the cash went. Never the cashier. */
    @Transactional
    public Shift verify(String shiftNo, String by, String depositRef, String remarks) {
        Shift s = shifts.lock(shiftNo).orElseThrow(() -> new HisException("No such shift " + shiftNo));
        if (!"CLOSED".equals(s.status())) {
            throw new HisException(s.isOpen() ? shiftNo + " is still open." : shiftNo + " is already verified.");
        }
        if (s.cashier().equals(by)) {
            throw new HisException("This is your own shift: someone else must verify it.");
        }
        if (depositRef == null || depositRef.isBlank()) {
            throw new HisException("Enter the bank deposit slip or handover reference for the cash.");
        }
        if (s.variance().signum() != 0 && (remarks == null || remarks.isBlank())) {
            throw new HisException("The shift has a variance of " + s.variance().setScale(2)
                    + " INR: record what was decided (e.g. recovered from cashier, written off).");
        }
        shifts.verify(s.id(), by, depositRef.trim(), blankToNull(remarks), clock.instant());
        return shifts.byNo(shiftNo).orElseThrow();
    }

    private static BigDecimal nonNegative(BigDecimal v, String what) {
        BigDecimal x = v == null ? BigDecimal.ZERO : v;
        if (x.signum() < 0 || x.scale() > 2) {
            throw new HisException("The " + what + " is an amount of zero or more.");
        }
        return x.setScale(2);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}

package com.cityhospital.billing.web;

import com.cityhospital.billing.bill.BillingException;
import com.cityhospital.billing.config.BillingProperties;
import com.cityhospital.billing.fault.FaultSwitches;
import com.cityhospital.billing.hpg.ConnectionStore;
import com.cityhospital.billing.hpg.HpgHttp;
import com.cityhospital.billing.his.CashierService;
import com.cityhospital.billing.his.HisRepository;
import com.cityhospital.billing.his.HisService;
import com.cityhospital.billing.his.Model.Encounter;
import com.cityhospital.billing.his.Model.Shift;
import com.cityhospital.billing.his.ShiftRepository;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** The cash counter (shifts) and the day-end report. */
@Controller
public class CashController {

    private final CashierService cashier;
    private final ShiftRepository shifts;
    private final HisRepository his;
    private final HisService service;
    private final BillingProperties properties;
    private final Clock clock;
    private final ConnectionStore connections;
    private final FaultSwitches faults;
    private final HpgHttp http;

    public CashController(CashierService cashier, ShiftRepository shifts, HisRepository his, HisService service,
            BillingProperties properties, Clock clock, ConnectionStore connections, FaultSwitches faults, HpgHttp http) {
        this.connections = connections;
        this.faults = faults;
        this.http = http;
        this.cashier = cashier;
        this.shifts = shifts;
        this.his = his;
        this.service = service;
        this.properties = properties;
        this.clock = clock;
    }

    @ModelAttribute
    void common(Model model) {
        model.addAttribute("connection", connections.get().orElse(null));
        model.addAttribute("activeFaults", faults.active());
        model.addAttribute("breaker", http.breakerState().name());
    }

    static boolean supervisor(Authentication auth) {
        return auth.getAuthorities().stream().map(a -> a.getAuthority())
                .anyMatch(a -> a.equals("ROLE_MANAGER") || a.equals("ROLE_FINANCE") || a.equals("ROLE_ADMIN"));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GetMapping("/shifts")
    String shifts(Authentication auth, Model model) {
        Shift mine = shifts.openShift(auth.getName()).orElse(null);
        model.addAttribute("mine", mine);
        model.addAttribute("mineReceipts", mine == null ? List.of() : shifts.receipts(mine.id()));
        boolean sup = supervisor(auth);
        model.addAttribute("supervisor", sup);
        model.addAttribute("recent", shifts.recent(60).stream()
                .filter(s -> sup || s.cashier().equals(auth.getName())).toList());
        model.addAttribute("notes", CashierService.NOTES);
        return "shifts";
    }

    @PostMapping("/shifts")
    String open(@RequestParam String counter, @RequestParam(required = false) BigDecimal openingFloat,
            Authentication auth, RedirectAttributes flash) {
        try {
            Shift s = cashier.open(auth.getName(), counter, openingFloat);
            flash.addFlashAttribute("msg", "Shift " + s.shiftNo() + " opened at " + s.counter() + ".");
        } catch (BillingException e) {
            flash.addFlashAttribute("err", e.getMessage());
        }
        return "redirect:/shifts";
    }

    @PostMapping("/shifts/{no}/close")
    String close(@PathVariable String no, @RequestParam List<Integer> notes,
            @RequestParam(required = false) BigDecimal coins, @RequestParam(required = false) BigDecimal card,
            @RequestParam(required = false) BigDecimal upi, @RequestParam(required = false) String remarks,
            Authentication auth, RedirectAttributes flash) {
        try {
            Shift s = cashier.close(no, auth.getName(), notes, coins, card, upi, remarks);
            flash.addFlashAttribute("msg", s.shiftNo() + " closed. Variance " + s.variance().setScale(2) + " INR.");
            return "redirect:/shifts/" + no;
        } catch (BillingException e) {
            flash.addFlashAttribute("err", e.getMessage());
            return "redirect:/shifts";
        }
    }

    @PostMapping("/shifts/{no}/verify")
    String verify(@PathVariable String no, @RequestParam(required = false) String depositRef,
            @RequestParam(required = false) String remarks, Authentication auth, RedirectAttributes flash) {
        try {
            cashier.verify(no, auth.getName(), depositRef, remarks);
            flash.addFlashAttribute("msg", no + " verified.");
        } catch (BillingException e) {
            flash.addFlashAttribute("err", e.getMessage());
        }
        return "redirect:/shifts/" + no;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GetMapping("/shifts/{no}")
    String shift(@PathVariable String no, Authentication auth, Model model) {
        Shift s = shifts.byNo(no).orElseThrow(() -> new com.cityhospital.billing.his.HisException("No shift " + no));
        boolean sup = supervisor(auth);
        if (!sup && !s.cashier().equals(auth.getName())) {
            throw new org.springframework.security.access.AccessDeniedException("Not your shift");
        }
        model.addAttribute("s", s);
        model.addAttribute("supervisor", sup);
        model.addAttribute("receipts", shifts.receipts(s.id()));
        model.addAttribute("encounters", shifts.receipts(s.id()).stream().map(r -> r.encounterId()).distinct()
                .collect(Collectors.toMap(id -> id, id -> his.encounter(id).orElseThrow())));
        // the system figure is shown only once the drawer has been counted (blind close)
        model.addAttribute("expectedNow", !s.isOpen() ? null : sup ? cashier.expected(s) : null);
        return "shift";
    }

    // ------------------------------------------------------------------ day-end report

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GetMapping("/reports/day")
    String day(@RequestParam(required = false) LocalDate date, Model model) {
        LocalDate d = date != null ? date : LocalDate.ofInstant(clock.instant(), properties.zone());
        Instant from = d.atStartOfDay(properties.zone()).toInstant();
        Instant to = d.plusDays(1).atStartOfDay(properties.zone()).toInstant();
        model.addAttribute("date", d);
        model.addAttribute("from", from);
        model.addAttribute("to", to);

        var rows = shifts.collections(from, to);
        List<String> modes = List.of("CASH", "CARD", "UPI", "ONLINE");
        Map<String, BigDecimal[]> byMode = new LinkedHashMap<>();   // mode -> [advance, payment, refund, net]
        for (String m : modes) {
            byMode.put(m, new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO});
        }
        BigDecimal[] total = {BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
        int count = 0;
        for (var r : rows) {
            int col = switch (r.kind()) {
                case "ADVANCE" -> 0;
                case "PAYMENT" -> 1;
                default -> 2;
            };
            BigDecimal[] line = byMode.get(r.mode());
            line[col] = line[col].add(r.amount());
            total[col] = total[col].add(r.amount());
            BigDecimal signed = col == 2 ? r.amount().negate() : r.amount();
            line[3] = line[3].add(signed);
            total[3] = total[3].add(signed);
            count += r.count();
        }
        model.addAttribute("byMode", byMode);
        model.addAttribute("total", total);
        model.addAttribute("receiptCount", count);
        model.addAttribute("departments", shifts.byDepartment(from, to));

        var dayShifts = shifts.during(from, to);
        model.addAttribute("shifts", dayShifts);
        model.addAttribute("openShifts", dayShifts.stream().filter(Shift::isOpen).count());
        model.addAttribute("unverified", dayShifts.stream().filter(s -> "CLOSED".equals(s.status())).count());
        model.addAttribute("variance", dayShifts.stream().filter(s -> s.variance() != null).map(Shift::variance)
                .reduce(BigDecimal.ZERO, BigDecimal::add));

        var billed = shifts.billed(from, to);
        model.addAttribute("billed", billed);
        model.addAttribute("billedGross", billed.stream().map(ShiftRepository.Billed::gross).reduce(BigDecimal.ZERO, BigDecimal::add));
        model.addAttribute("billedPayer", billed.stream().map(ShiftRepository.Billed::payer).reduce(BigDecimal.ZERO, BigDecimal::add));
        model.addAttribute("billedPatient", billed.stream().map(ShiftRepository.Billed::patient).reduce(BigDecimal.ZERO, BigDecimal::add));
        model.addAttribute("gst", shifts.billedCategory("TAX", from, to));
        model.addAttribute("discounts", shifts.billedCategory("DISCOUNT", from, to).negate());
        model.addAttribute("packages", shifts.billedCategory("PACKAGE", from, to));

        // positions now (not as at the report date): what is held, owed by patients, owed by payers
        model.addAttribute("depositsHeld", shifts.depositsHeld());
        List<Map<String, Object>> owing = new ArrayList<>();
        BigDecimal owed = BigDecimal.ZERO;
        for (String status : List.of("BILLED", "DISCHARGED")) {
            for (Encounter e : his.encounters(null, status, 1000)) {
                BigDecimal bal = service.account(e.id()).balance();
                if (bal.signum() > 0) {
                    owed = owed.add(bal);
                    owing.add(Map.of("e", e, "patient", his.patient(e.patientId()).orElseThrow(), "balance", bal));
                }
            }
        }
        model.addAttribute("owing", owing);
        model.addAttribute("owed", owed);
        model.addAttribute("claimsOutstanding", his.ageing(clock.instant()).stream()
                .map(HisRepository.Ageing::outstanding).reduce(BigDecimal.ZERO, BigDecimal::add));
        model.addAttribute("generatedAt", clock.instant());
        return "day-report";
    }

}

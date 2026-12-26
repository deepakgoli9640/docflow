package com.cityhospital.billing.web;

import com.cityhospital.billing.bill.Bill;
import com.cityhospital.billing.bill.BillingException;
import com.cityhospital.billing.config.BillingProperties;
import com.cityhospital.billing.fault.FaultSwitches;
import com.cityhospital.billing.his.HisRepository;
import com.cityhospital.billing.his.HisService;
import com.cityhospital.billing.his.Model.Encounter;
import com.cityhospital.billing.his.Model.Invoice;
import com.cityhospital.billing.his.Model.Patient;
import com.cityhospital.billing.his.Model.Receipt;
import com.cityhospital.billing.his.Model.ServiceItem;
import com.cityhospital.billing.his.NewPatient;
import com.cityhospital.billing.hpg.ConnectionStore;
import com.cityhospital.billing.hpg.HpgCallException;
import com.cityhospital.billing.hpg.HpgHttp;
import com.cityhospital.billing.outbox.Dispatcher;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.math.BigDecimal;
import java.security.Principal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Front office and billing desk: patients, visits, admissions, charges, bills, money.
 * Pages read in one REPEATABLE READ transaction: every figure on a page comes from the same snapshot, even
 * when a webhook commits money halfway through rendering (otherwise "Refunded 0.00" could sit next to the
 * refund voucher that a later query already sees).
 */
@Controller
public class HisController {

    private final HisService service;
    private final HisRepository his;
    private final com.cityhospital.billing.his.ShiftRepository shifts;
    private final Dispatcher dispatcher;
    private final ConnectionStore connections;
    private final FaultSwitches faults;
    private final HpgHttp http;
    private final BillingProperties properties;
    private final Clock clock;

    public HisController(HisService service, HisRepository his, com.cityhospital.billing.his.ShiftRepository shifts,
            Dispatcher dispatcher, ConnectionStore connections,
            FaultSwitches faults, HpgHttp http, BillingProperties properties, Clock clock) {
        this.service = service;
        this.his = his;
        this.shifts = shifts;
        this.dispatcher = dispatcher;
        this.connections = connections;
        this.faults = faults;
        this.http = http;
        this.properties = properties;
        this.clock = clock;
    }

    @ModelAttribute
    void common(Model model) {
        model.addAttribute("connection", connections.get().orElse(null));
        model.addAttribute("activeFaults", faults.active());
        model.addAttribute("breaker", http.breakerState().name());
    }

    // ------------------------------------------------------------------ patients

    @GetMapping("/patients")
    String patients(@RequestParam(required = false) String q, Model model) {
        if (!model.containsAttribute("newPatient")) {
            model.addAttribute("newPatient", new NewPatient("", "FEMALE", null, "", "", ""));
        }
        model.addAttribute("patients", his.searchPatients(q, 100));
        model.addAttribute("q", q);
        return "patients";
    }

    @PostMapping("/patients")
    String register(@Valid @ModelAttribute("newPatient") NewPatient form, BindingResult errors, Model model,
            RedirectAttributes flash) {
        if (errors.hasErrors()) {
            return patients(null, model);
        }
        try {
            Patient p = service.register(form);
            flash.addFlashAttribute("msg", "Registered " + p.name() + " as UHID " + p.uhid() + ".");
            return "redirect:/patients/" + p.uhid();
        } catch (BillingException e) {
            model.addAttribute("err", e.getMessage());
            return patients(null, model);
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GetMapping("/patients/{uhid}")
    String patient(@PathVariable String uhid, Model model) {
        Patient p = service.patient(uhid);
        model.addAttribute("p", p);
        model.addAttribute("age", p.age(LocalDate.now(clock.withZone(properties.zone()))));
        List<Encounter> encounters = his.encountersOf(p.id());
        model.addAttribute("encounters", encounters);
        model.addAttribute("accounts", encounters.stream()
                .collect(Collectors.toMap(Encounter::id, e -> service.account(e.id()))));
        model.addAttribute("consultations", his.services().stream()
                .filter(s -> "CONSULTATION".equals(s.category()) && !"VISIT-IP".equals(s.code())).toList());
        model.addAttribute("rooms", List.of("GENERAL", "SEMI_PRIVATE", "PRIVATE", "DELUXE", "ICU"));
        model.addAttribute("roomRates", his.tariffs().stream().filter(t -> "ROOM-RENT".equals(t.serviceCode())
                && "CASH".equals(t.ratePlan())).collect(Collectors.toMap(t -> t.roomCategory(), t -> t.rate())));
        return "patient";
    }

    @PostMapping("/patients/{uhid}/op-visit")
    String opVisit(@PathVariable String uhid, @RequestParam String consultation, @RequestParam String doctor,
            Principal user, RedirectAttributes flash) {
        try {
            Encounter e = service.openOpVisit(uhid, consultation, doctor, user.getName());
            flash.addFlashAttribute("msg", "OP visit " + e.encounterNo() + " opened.");
            return "redirect:/encounters/" + e.encounterNo();
        } catch (BillingException e) {
            flash.addFlashAttribute("err", e.getMessage());
            return "redirect:/patients/" + uhid;
        }
    }

    @PostMapping("/patients/{uhid}/admit")
    String admit(@PathVariable String uhid, @RequestParam String department, @RequestParam String doctor,
            @RequestParam String roomCategory, @RequestParam String bed, Principal user, RedirectAttributes flash) {
        try {
            Encounter e = service.admit(uhid, department, doctor, roomCategory, bed, user.getName());
            flash.addFlashAttribute("msg", "Admitted as " + e.encounterNo() + ". Collect the advance deposit.");
            return "redirect:/encounters/" + e.encounterNo();
        } catch (BillingException e) {
            flash.addFlashAttribute("err", e.getMessage());
            return "redirect:/patients/" + uhid;
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GetMapping("/inpatients")
    String inpatients(Model model) {
        List<Encounter> admitted = his.encounters("IP", "ADMITTED", 500);
        model.addAttribute("admitted", admitted);
        model.addAttribute("patients", admitted.stream().map(Encounter::patientId).distinct()
                .collect(Collectors.toMap(id -> id, id -> his.patient(id).orElseThrow())));
        model.addAttribute("accounts", admitted.stream()
                .collect(Collectors.toMap(Encounter::id, e -> service.account(e.id()))));
        model.addAttribute("recent", his.encounters(null, null, 30));
        model.addAttribute("allPatients", his.encounters(null, null, 30).stream().map(Encounter::patientId).distinct()
                .collect(Collectors.toMap(id -> id, id -> his.patient(id).orElseThrow())));
        return "inpatients";
    }

    // ------------------------------------------------------------------ encounter (the billing workspace)

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GetMapping("/encounters/{no}")
    String encounter(@PathVariable String no, Model model, java.security.Principal user) {
        Encounter e = service.encounter(no);
        model.addAttribute("myShift", user == null ? null : shifts.openShift(user.getName()).orElse(null));
        model.addAttribute("e", e);
        model.addAttribute("p", his.patient(e.patientId()).orElseThrow());
        model.addAttribute("account", service.account(e.id()));
        model.addAttribute("excess", service.excess(e));
        model.addAttribute("refundsInFlight", his.refundsInFlight(e.id()));
        model.addAttribute("charges", his.charges(e.id(), true));
        model.addAttribute("invoices", his.invoices(e.id()));
        model.addAttribute("binding", his.bindingInvoice(e.id()).orElse(null));
        model.addAttribute("links", his.links(e.id()));
        model.addAttribute("receipts", his.receipts(e.id()));
        Map<String, List<ServiceItem>> byCategory = new LinkedHashMap<>();
        for (ServiceItem s : his.services()) {
            if (!"ROOM".equals(s.category()) && !"NURSING".equals(s.category()) && !"ADMIN".equals(s.category())
                    && (e.isIp() || !"VISIT-IP".equals(s.code()))) {
                byCategory.computeIfAbsent(s.category(), k -> new java.util.ArrayList<>()).add(s);
            }
        }
        model.addAttribute("serviceGroups", byCategory);
        model.addAttribute("today", LocalDate.now(clock.withZone(properties.zone())));
        var coverage = his.coverage(e.id()).orElse(null);
        model.addAttribute("coverage", coverage);
        model.addAttribute("payer", coverage == null ? null : his.payer(coverage.payerCode()).orElse(null));
        model.addAttribute("payers", his.payers());
        model.addAttribute("preauths", his.preauths(e.id()));
        model.addAttribute("approved", his.approvedTotal(e.id()));
        model.addAttribute("claim", his.claimOf(e.id()).orElse(null));
        var ep = his.encounterPackage(e.id()).orElse(null);
        model.addAttribute("pkg", ep);
        model.addAttribute("pkgDef", ep == null ? null : his.packageDef(ep.packageCode()).orElse(null));
        var rates = his.packageRates();
        model.addAttribute("packages", his.packages().stream()
                .filter(p -> rates.getOrDefault(p.code(), Map.of()).containsKey(e.roomCategory())).toList());
        model.addAttribute("packageRates", rates);
        model.addAttribute("discounts", his.discounts(e.id()));
        model.addAttribute("discountScopes", new java.util.TreeSet<>(HisService.DISCOUNT_SCOPES));
        model.addAttribute("discountReasons", new java.util.TreeSet<>(HisService.DISCOUNT_REASONS));
        // what the bill adds to the plain charges: package, in-package lines, GST, discounts
        model.addAttribute("adjustments", e.isOpen() ? service.billLines(e).stream()
                .filter(l -> l.chargeId() == null || l.remark() != null).toList() : List.of());
        return "encounter";
    }

    @PostMapping("/encounters/{no}/coverage")
    String coverage(@PathVariable String no, @RequestParam String payerCode, @RequestParam String policyNo,
            @RequestParam String memberId, @RequestParam BigDecimal sumInsured,
            @RequestParam(required = false) BigDecimal copayPct, @RequestParam(required = false) BigDecimal roomRentLimit,
            Principal user, RedirectAttributes flash) {
        return act(no, flash, () -> {
            service.attachCoverage(no, payerCode, policyNo, memberId, sumInsured, copayPct, roomRentLimit, user.getName());
            return "Payer attached. Charges are now at the payer's agreed tariff.";
        });
    }

    @PostMapping("/encounters/{no}/preauth")
    String preauth(@PathVariable String no, @RequestParam BigDecimal amount, @RequestParam String diagnosis,
            Principal user, RedirectAttributes flash) {
        return act(no, flash, () -> {
            var p = service.requestPreauth(no, amount, diagnosis, user.getName());
            return p.kind().equals("INITIAL") ? "Pre-authorisation " + p.preauthNo() + " sent to the TPA."
                    : "Enhancement " + p.preauthNo() + " sent to the TPA.";
        });
    }

    @PostMapping("/encounters/{no}/preauth/{pa}/decision")
    String decide(@PathVariable String no, @PathVariable String pa, @RequestParam String decision,
            @RequestParam(required = false) BigDecimal approved, @RequestParam(required = false) String tpaReference,
            @RequestParam(required = false) String remarks, Principal user, RedirectAttributes flash) {
        return act(no, flash, () -> {
            var p = service.decidePreauth(pa, decision, approved, tpaReference, remarks, user.getName());
            return p.preauthNo() + ": " + p.status() + (p.approvedAmount() == null ? "" : " for " + p.approvedAmount() + " INR");
        });
    }

    @PostMapping("/encounters/{no}/package")
    String applyPackage(@PathVariable String no, @RequestParam String packageCode, Principal user,
            RedirectAttributes flash) {
        return act(no, flash, () -> {
            var p = service.applyPackage(no, packageCode, user.getName());
            return "Package applied at " + p.price() + " INR. Charges it includes are absorbed; the rest is billed on top.";
        });
    }

    @PostMapping("/encounters/{no}/discounts")
    String requestDiscount(@PathVariable String no, @RequestParam String scope, @RequestParam String kind,
            @RequestParam BigDecimal value, @RequestParam String reasonType, @RequestParam String reason,
            Principal user, RedirectAttributes flash) {
        return act(no, flash, () -> {
            service.requestDiscount(no, scope, kind, value, reasonType, reason, user.getName());
            return "Discount requested. It applies once a manager approves it.";
        });
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GetMapping("/approvals")
    String approvals(Model model) {
        var pending = his.pendingDiscounts();
        Map<java.util.UUID, Encounter> encounters = new java.util.HashMap<>();
        Map<java.util.UUID, BigDecimal> billed = new java.util.HashMap<>();
        for (var d : pending) {
            Encounter e = his.encounter(d.encounterId()).orElseThrow();
            encounters.put(e.id(), e);
            billed.put(e.id(), service.account(e.id()).charges());
        }
        model.addAttribute("pending", pending);
        model.addAttribute("encounters", encounters);
        model.addAttribute("billed", billed);
        model.addAttribute("patients", encounters.values().stream().map(Encounter::patientId).distinct()
                .collect(Collectors.toMap(id -> id, id -> his.patient(id).orElseThrow())));
        return "approvals";
    }

    @PostMapping("/discounts/{id}/decision")
    String decideDiscount(@PathVariable java.util.UUID id, @RequestParam boolean approve,
            @RequestParam(required = false) String remarks, @RequestParam(required = false) String back,
            Principal user, RedirectAttributes flash) {
        try {
            var d = service.decideDiscount(id, approve, remarks, user.getName());
            flash.addFlashAttribute("msg", "Discount " + d.status().toLowerCase() + ".");
        } catch (BillingException ex) {
            flash.addFlashAttribute("err", ex.getMessage());
        }
        return back != null && back.startsWith("/encounters/") ? "redirect:" + back : "redirect:/approvals";
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GetMapping("/claims")
    String claims(@RequestParam(required = false) String status, Model model) {
        var list = his.claims(status == null || status.isBlank() ? null : status, 300);
        model.addAttribute("claims", list);
        model.addAttribute("status", status);
        model.addAttribute("ageing", his.ageing(clock.instant()));
        model.addAttribute("now", clock.instant());
        model.addAttribute("payerNames", his.payers().stream().collect(Collectors.toMap(p -> p.code(), p -> p.name())));
        model.addAttribute("encounters", list.stream().map(c -> c.encounterId()).distinct()
                .collect(Collectors.toMap(id -> id, id -> his.encounter(id).orElseThrow())));
        model.addAttribute("patients", list.stream().map(c -> his.encounter(c.encounterId()).orElseThrow().patientId())
                .distinct().collect(Collectors.toMap(id -> id, id -> his.patient(id).orElseThrow())));
        return "claims";
    }

    @PostMapping("/claims/{no}/settle")
    String settleClaim(@PathVariable String no, @RequestParam BigDecimal settled,
            @RequestParam(required = false) BigDecimal tds, @RequestParam(required = false) String utr,
            @RequestParam(required = false) String action, @RequestParam(required = false) String remarks,
            Principal user, RedirectAttributes flash) {
        try {
            var c = service.settleClaim(no, settled, tds, utr, action, remarks, user.getName());
            flash.addFlashAttribute("msg", c.claimNo() + " " + c.status() + ": received " + c.settledAmount()
                    + ", TDS " + c.tdsAmount() + ", disallowed " + c.disallowedAmount()
                    + ("BILL_PATIENT".equals(c.disallowanceAction()) ? " (billed to the patient)" : ""));
        } catch (BillingException e) {
            flash.addFlashAttribute("err", e.getMessage());
        }
        return "redirect:/claims";
    }

    @PostMapping("/encounters/{no}/charges")
    String postCharge(@PathVariable String no, @RequestParam String serviceCode,
            @RequestParam(defaultValue = "1") BigDecimal quantity, @RequestParam(required = false) BigDecimal amount,
            @RequestParam(required = false) String note,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate serviceDate,
            Principal user, RedirectAttributes flash) {
        return act(no, flash, () -> {
            var c = service.postCharge(no, serviceCode, quantity, amount, note, serviceDate, user.getName());
            return "Posted " + c.description() + ": " + c.amount() + " INR.";
        });
    }

    @PostMapping("/encounters/{no}/charges/{id}/cancel")
    String cancelCharge(@PathVariable String no, @PathVariable long id, @RequestParam String reason, Principal user,
            RedirectAttributes flash) {
        return act(no, flash, () -> {
            service.cancelCharge(no, id, reason, user.getName());
            return "Charge cancelled (kept on record with the reason).";
        });
    }

    @PostMapping("/encounters/{no}/interim-bill")
    String interim(@PathVariable String no, Principal user, RedirectAttributes flash) {
        try {
            Invoice inv = service.interimBill(no, user.getName());
            return "redirect:/invoices/" + inv.invoiceNo();
        } catch (BillingException ex) {
            flash.addFlashAttribute("err", ex.getMessage());
            return "redirect:/encounters/" + no;
        }
    }

    @PostMapping("/encounters/{no}/bill")
    String bill(@PathVariable String no, Principal user, RedirectAttributes flash) {
        return act(no, flash, () -> {
            Invoice inv = service.opBill(no, user.getName());
            return "Bill " + inv.invoiceNo() + " made: " + inv.netPayable() + " INR to collect.";
        });
    }

    @PostMapping("/encounters/{no}/discharge")
    String discharge(@PathVariable String no, Principal user, RedirectAttributes flash) {
        return act(no, flash, () -> {
            Invoice inv = service.discharge(no, user.getName());
            BigDecimal net = inv.netPayable();
            return "Discharged. Final bill " + inv.invoiceNo() + ": " + (net.signum() > 0 ? net + " INR to collect."
                    : net.signum() < 0 ? net.negate() + " INR to refund to the patient." : "nothing more to pay.");
        });
    }

    @PostMapping("/encounters/{no}/online")
    String online(@PathVariable String no, @RequestParam String purpose, @RequestParam BigDecimal amount,
            Principal user, RedirectAttributes flash) {
        return act(no, flash, () -> {
            Bill link = service.requestOnline(no, purpose, amount, user.getName());
            dispatcher.kick();
            return "Payment link " + link.billNo() + " for " + link.amount()
                    + " INR requested from HPG. HPG sends it to the patient by email.";
        });
    }

    @PostMapping("/encounters/{no}/counter")
    String counter(@PathVariable String no, @RequestParam String kind, @RequestParam String mode,
            @RequestParam BigDecimal amount, @RequestParam(required = false) String reference, Principal user,
            RedirectAttributes flash) {
        return act(no, flash, () -> {
            Receipt r = service.collectAtCounter(no, kind, mode, amount, reference, user.getName());
            return "Receipt " + r.receiptNo() + ": " + r.amount() + " INR by " + r.mode() + ".";
        });
    }

    @PostMapping("/encounters/{no}/refund-online")
    String refundOnline(@PathVariable String no, @RequestParam String reason, Principal user, RedirectAttributes flash) {
        return act(no, flash, () -> {
            var refunds = service.refundExcessOnline(no, reason, user.getName());
            dispatcher.kick();
            return refunds.size() + " refund(s) of " + refunds.stream().map(r -> r.amount().toPlainString())
                    .collect(Collectors.joining(" + ")) + " INR sent to HPG against the patient's online payments.";
        });
    }

    @PostMapping("/encounters/{no}/refund-counter")
    String refundCounter(@PathVariable String no, @RequestParam String mode, @RequestParam BigDecimal amount,
            @RequestParam(required = false) String reference, Principal user, RedirectAttributes flash) {
        return act(no, flash, () -> {
            Receipt r = service.refundAtCounter(no, mode, amount, reference, user.getName());
            return "Refund voucher " + r.receiptNo() + ": " + r.amount() + " INR paid back by " + r.mode() + ".";
        });
    }

    // ------------------------------------------------------------------ documents and masters

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GetMapping("/invoices/{no}")
    String invoice(@PathVariable String no, Model model) {
        Invoice inv = his.invoiceByNo(no).orElseThrow(() -> new BillingException("No bill " + no));
        Encounter e = his.encounter(inv.encounterId()).orElseThrow();
        var lines = his.lines(inv.id());
        model.addAttribute("inv", inv);
        model.addAttribute("e", e);
        model.addAttribute("p", his.patient(e.patientId()).orElseThrow());
        model.addAttribute("groups", lines.stream().collect(Collectors.groupingBy(l -> l.category(), LinkedHashMap::new,
                Collectors.toList())));
        model.addAttribute("receipts", his.receipts(e.id()).stream()
                .filter(r -> !r.createdAt().isAfter(inv.createdAt())).toList());
        model.addAttribute("coverage", his.coverage(e.id()).orElse(null));
        model.addAttribute("payer", inv.payerCode() == null ? null : his.payer(inv.payerCode()).orElse(null));
        model.addAttribute("claim", his.claimOf(e.id()).filter(c -> c.invoiceId().equals(inv.id())).orElse(null));
        return "invoice";
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GetMapping("/receipts/{no}")
    String receipt(@PathVariable String no, Model model) {
        Receipt r = his.receiptByNo(no).orElseThrow(() -> new BillingException("No receipt " + no));
        Encounter e = his.encounter(r.encounterId()).orElseThrow();
        model.addAttribute("r", r);
        model.addAttribute("e", e);
        model.addAttribute("p", his.patient(e.patientId()).orElseThrow());
        model.addAttribute("inv", r.invoiceId() == null ? null : his.invoice(r.invoiceId()).orElse(null));
        model.addAttribute("words", AmountInWords.rupees(r.amount()));
        return "receipt";
    }

    @GetMapping("/tariff")
    String tariff(Model model) {
        model.addAttribute("services", his.services());
        model.addAttribute("rates", his.tariffs().stream().collect(Collectors.groupingBy(t -> t.serviceCode())));
        model.addAttribute("packages", his.packages());
        model.addAttribute("packageRates", his.packageRates());
        return "tariff";
    }

    private String act(String no, RedirectAttributes flash, Supplier<String> action) {
        try {
            flash.addFlashAttribute("msg", action.get());
        } catch (BillingException | HpgCallException e) {
            flash.addFlashAttribute("err", e.getMessage());
        }
        return "redirect:/encounters/" + no;
    }
}

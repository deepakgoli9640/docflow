package com.cityhospital.billing.his;

import com.cityhospital.billing.bill.Bill;
import com.cityhospital.billing.bill.BillRepository;
import com.cityhospital.billing.bill.BillService;
import com.cityhospital.billing.bill.MoneyEvents;
import com.cityhospital.billing.bill.NewBill;
import com.cityhospital.billing.bill.Refund;
import com.cityhospital.billing.config.BillingProperties;
import com.cityhospital.billing.his.Model.Account;
import com.cityhospital.billing.his.Model.Charge;
import com.cityhospital.billing.his.Model.Claim;
import com.cityhospital.billing.his.Model.Coverage;
import com.cityhospital.billing.his.Model.Payer;
import com.cityhospital.billing.his.Model.Preauth;
import com.cityhospital.billing.his.Model.Encounter;
import com.cityhospital.billing.his.Model.Invoice;
import com.cityhospital.billing.his.Model.Patient;
import com.cityhospital.billing.his.Model.Receipt;
import com.cityhospital.billing.his.Model.ServiceItem;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The hospital's billing rules, as a corporate hospital's HIS billing module applies them:
 * <ul>
 * <li>a patient is registered once and keeps one UHID for life;</li>
 * <li>an OP visit or IP admission (an encounter) collects charges priced from the tariff for the patient's rate
 * plan and room category; bed-days are posted automatically, once per day;</li>
 * <li>an IP patient pays an advance deposit; interim bills show the running total; discharge produces the
 * final bill, which deducts the money already held;</li>
 * <li>every rupee in or out has a numbered receipt or refund voucher: online money through HPG payment links and
 * refunds, counter money in cash, card or UPI.</li>
 * </ul>
 * Each encounter is locked (SELECT ... FOR UPDATE) while its charges, bills or money change.
 */
@Service
public class HisService {

    public static final Set<String> ROOM_CATEGORIES = Set.of("GENERAL", "SEMI_PRIVATE", "PRIVATE", "DELUXE", "ICU");
    public static final Set<String> COUNTER_MODES = Set.of("CASH", "CARD", "UPI");

    private final HisRepository his;
    private final ShiftRepository shifts;
    private final BillService billService;
    private final BillRepository bills;
    private final BillingProperties properties;
    private final Clock clock;

    public HisService(HisRepository his, ShiftRepository shifts, BillService billService, BillRepository bills,
            BillingProperties properties, Clock clock) {
        this.his = his;
        this.shifts = shifts;
        this.billService = billService;
        this.bills = bills;
        this.properties = properties;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ registration

    @Transactional
    public Patient register(NewPatient in) {
        String phone = in.phone().trim();
        String name = in.name().trim().replaceAll("\\s+", " ");
        for (Patient p : his.patientsWithPhone(phone)) {
            if (p.name().equalsIgnoreCase(name)) {
                throw new HisException(name + " with phone " + phone + " is already registered as UHID " + p.uhid()
                        + ". Use that record: one patient, one UHID.");
            }
        }
        Instant now = clock.instant();
        Patient p = new Patient(UUID.randomUUID(), "CH" + his.next("uhid_seq"), name, in.gender(), in.dateOfBirth(),
                phone, blankToNull(in.email()), blankToNull(in.address()), now);
        his.insert(p);
        return p;
    }

    public Patient patient(String uhid) {
        return his.patientByUhid(uhid).orElseThrow(() -> new HisException("No patient with UHID " + uhid));
    }

    // ------------------------------------------------------------------ encounters

    /** An outpatient visit: registration fee on the first visit, then the consultation. */
    @Transactional
    public Encounter openOpVisit(String uhid, String consultationCode, String doctor, String by) {
        Patient p = patient(uhid);
        ServiceItem consult = his.service(consultationCode)
                .filter(s -> "CONSULTATION".equals(s.category()) && !"VISIT-IP".equals(s.code()))
                .orElseThrow(() -> new HisException("Choose an outpatient consultation."));
        Encounter e = newEncounter(p, "OP", consult.department(), required(doctor, "doctor"), null, null);
        Instant now = clock.instant();
        if (his.encountersOf(p.id()).size() == 1) {
            charge(e, "REG-FEE", BigDecimal.ONE, null, null, today(), "MANUAL", by, now);
        }
        charge(e, consult.code(), BigDecimal.ONE, null, null, today(), "MANUAL", by, now);
        return e;
    }

    /** An inpatient admission: admission file charge, then bed-days from today. */
    @Transactional
    public Encounter admit(String uhid, String department, String doctor, String roomCategory, String bed, String by) {
        Patient p = patient(uhid);
        if (!ROOM_CATEGORIES.contains(roomCategory)) {
            throw new HisException("Choose a room category.");
        }
        boolean alreadyIn = his.encountersOf(p.id()).stream()
                .anyMatch(x -> x.isIp() && "ADMITTED".equals(x.status()));
        if (alreadyIn) {
            throw new HisException(p.name() + " (" + p.uhid() + ") is already admitted. Discharge first.");
        }
        Encounter e = newEncounter(p, "IP", required(department, "department"), required(doctor, "doctor"),
                roomCategory, required(bed, "bed"));
        Instant now = clock.instant();
        if (his.encountersOf(p.id()).size() == 1) {
            charge(e, "REG-FEE", BigDecimal.ONE, null, null, today(), "MANUAL", by, now);
        }
        charge(e, "MRD-FEE", BigDecimal.ONE, null, null, today(), "MANUAL", by, now);
        postBedDays(e, today());
        return e;
    }

    public Encounter encounter(String encounterNo) {
        return his.encounterByNo(encounterNo).orElseThrow(() -> new HisException("No visit or admission " + encounterNo));
    }

    // ------------------------------------------------------------------ charges

    /**
     * Posts a charge at the tariff rate. Pharmacy and consumables have no fixed rate: their amount is entered
     * per issue.
     */
    @Transactional
    public Charge postCharge(String encounterNo, String serviceCode, BigDecimal quantity, BigDecimal amount,
            String note, LocalDate serviceDate, String by) {
        Encounter e = lockOpen(encounterNo);
        if (quantity == null || quantity.signum() <= 0 || quantity.scale() > 2) {
            throw new HisException("Enter a quantity above zero.");
        }
        LocalDate date = serviceDate == null ? today() : serviceDate;
        LocalDate opened = LocalDate.ofInstant(e.openedAt(), properties.zone());
        if (date.isBefore(opened) || date.isAfter(today())) {
            throw new HisException("The service date must be between " + opened + " and today.");
        }
        long id = charge(e, serviceCode, quantity, amount, note, date, "MANUAL", by, clock.instant())
                .orElseThrow();
        return his.charge(id).orElseThrow();
    }

    /** Charges are never deleted: a wrong one is cancelled with a reason, and stays visible. */
    @Transactional
    public void cancelCharge(String encounterNo, long chargeId, String reason, String by) {
        Encounter e = lockOpen(encounterNo);
        Charge c = his.charge(chargeId).filter(x -> x.encounterId().equals(e.id()))
                .orElseThrow(() -> new HisException("No such charge on " + encounterNo));
        if (c.cancelled()) {
            throw new HisException("That charge is already cancelled.");
        }
        his.cancelCharge(chargeId, required(reason, "reason") + " (by " + by + ")", clock.instant());
    }

    /**
     * Room rent and nursing for each day from admission up to (not including) {@code until}, at least the
     * admission day: the day a patient leaves is not charged, as with "per midnight" billing. Posting is
     * idempotent: a unique index allows one bed-day charge per service per date.
     */
    int postBedDays(Encounter e, LocalDate until) {
        LocalDate first = LocalDate.ofInstant(e.openedAt(), properties.zone());
        LocalDate end = until.isAfter(first) ? until : first.plusDays(1);
        int posted = 0;
        Instant now = clock.instant();
        for (LocalDate d = first; d.isBefore(end); d = d.plusDays(1)) {
            for (String code : List.of("ROOM-RENT", "NURSING")) {
                if (charge(e, code, BigDecimal.ONE, null, labelRoom(e.roomCategory()), d, "BED_DAY", "system", now)
                        .isPresent()) {
                    posted++;
                }
            }
        }
        return posted;
    }

    /** Posts the bed-days of every admitted patient up to today (run by a job, safe to repeat). */
    @Transactional
    public int postAllBedDays() {
        int n = 0;
        for (Encounter e : his.encounters("IP", "ADMITTED", 10_000)) {
            Encounter locked = his.lockEncounter(e.id()).orElseThrow();
            if ("ADMITTED".equals(locked.status())) {
                n += postBedDays(locked, today());
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ bills

    /** A running statement for an admitted patient. Not a demand for payment; nothing is closed. */
    @Transactional
    public Invoice interimBill(String encounterNo, String by) {
        Encounter e = lockOpen(encounterNo);
        if (!e.isIp()) {
            throw new HisException("Interim bills are for inpatients.");
        }
        postBedDays(e, today());
        return invoice(e, "INTERIM", "STATEMENT", by);
    }

    /** The OP bill: the visit's charges are final, what is still owed is collected. */
    @Transactional
    public Invoice opBill(String encounterNo, String by) {
        Encounter e = lockOpen(encounterNo);
        if (e.isIp()) {
            throw new HisException("Inpatients get a final bill at discharge.");
        }
        Invoice inv = invoice(e, "OP", "UNPAID", by);
        his.updateStatus(e.id(), "BILLED", null, clock.instant());
        settle(e.id());
        return his.invoice(inv.id()).orElseThrow();
    }

    /** Discharge: last bed-days, then the final bill, which deducts the advance and payments already held. */
    @Transactional
    public Invoice discharge(String encounterNo, String by) {
        Encounter e = lockOpen(encounterNo);
        if (!e.isIp()) {
            throw new HisException("Only an inpatient is discharged.");
        }
        postBedDays(e, today());
        Instant now = clock.instant();
        his.updateStatus(e.id(), "DISCHARGED", now, now);
        Invoice inv = invoice(e, "FINAL", "UNPAID", by);
        settle(e.id());
        return his.invoice(inv.id()).orElseThrow();
    }

    private Invoice invoice(Encounter e, String type, String status, String by) {
        if (his.charges(e.id(), false).isEmpty()) {
            throw new HisException("There are no charges to bill.");
        }
        List<Model.BillLine> lines = billLines(e);
        BigDecimal held = account(e.id()).held();
        Instant now = clock.instant();
        String prefix = switch (type) {
            case "OP" -> "OPB";
            case "INTERIM" -> "INT";
            default -> "FIN";
        };
        ClaimSplitter.Split split = splitFor(e, lines);
        Coverage cov = his.coverage(e.id()).orElse(null);
        Invoice inv = new Invoice(UUID.randomUUID(), number(prefix, "invoice_seq"), e.id(), type, split.gross(), held,
                split.patientAmount().subtract(held), status, by, now, cov == null ? null : cov.payerCode(),
                split.nonPayable(), split.proportionateCut(), split.copay(), split.overLimit(), split.payerAmount(),
                split.patientAmount());
        his.insert(inv, lines, cov == null ? null : split.lines());
        if (cov != null && !"INTERIM".equals(type) && split.payerAmount().signum() > 0) {
            Payer payer = his.payer(cov.payerCode()).orElseThrow();
            his.insert(new Claim(UUID.randomUUID(), number("CLM", "claim_seq"), e.id(), inv.id(), payer.code(),
                    split.payerAmount(), "SUBMITTED", null, null, null, null, null, null, now,
                    now.plus(java.time.Duration.ofDays(payer.creditDays())), null, null));
        }
        return inv;
    }

    /** The payer/patient split of these charges, under the encounter's coverage (no coverage: the patient pays all). */
    ClaimSplitter.Split splitFor(Encounter e, List<Model.BillLine> lines) {
        List<ClaimSplitter.Line> in = lines.stream()
                .map(c -> new ClaimSplitter.Line(c.category(), c.quantity(), c.unitRate(), c.amount())).toList();
        Coverage cov = his.coverage(e.id()).orElse(null);
        if (cov == null) {
            return ClaimSplitter.split(in, null, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        return ClaimSplitter.split(in, cov.roomRentLimit(), cov.copayPct(), payerCap(e, cov));
    }

    /** The most the payer pays: an insurer what its TPA approved, an employer its credit limit; never above the cover. */
    private BigDecimal payerCap(Encounter e, Coverage cov) {
        Payer payer = his.payer(cov.payerCode()).orElseThrow();
        BigDecimal cap = payer.isInsurer() ? his.approvedTotal(e.id()) : cov.sumInsured();
        return cap.min(cov.sumInsured());
    }

    /** The bill as it stands: charges, the package (if any), GST and approved discounts. */
    public List<Model.BillLine> billLines(Encounter e) {
        Model.EncounterPackage ep = his.encounterPackage(e.id()).orElse(null);
        Model.PackageDef pkg = ep == null ? null : his.packageDef(ep.packageCode()).orElseThrow();
        List<Model.Discount> approved = his.discounts(e.id()).stream().filter(d -> "APPROVED".equals(d.status()))
                .toList();
        return BillComposer.compose(his.charges(e.id(), false), pkg, ep == null ? null : ep.price(),
                ep == null ? null : LocalDate.ofInstant(ep.appliedAt(), properties.zone()), e.roomCategory(),
                his.gstRates(), approved);
    }

    // ------------------------------------------------------------------ packages and discounts

    /**
     * Puts an admission on a fixed-price package. The price is for the patient's room category; what the package
     * includes is absorbed, the rest is billed on top. Only before the final bill.
     */
    @Transactional
    public Model.EncounterPackage applyPackage(String encounterNo, String packageCode, String by) {
        Encounter e = lockOpen(encounterNo);
        if (!e.isIp()) {
            throw new HisException("Packages are for admissions.");
        }
        if (his.encounterPackage(e.id()).isPresent()) {
            throw new HisException(e.encounterNo() + " is already on a package.");
        }
        Model.PackageDef pkg = his.packageDef(packageCode).filter(Model.PackageDef::active)
                .orElseThrow(() -> new HisException("Unknown package " + packageCode));
        BigDecimal price = his.packagePrice(pkg.code(), e.roomCategory())
                .orElseThrow(() -> new HisException(pkg.name() + " has no price for a " + e.roomCategory() + " room."));
        Model.EncounterPackage ep = new Model.EncounterPackage(e.id(), pkg.code(), price, by, clock.instant());
        his.insert(ep);
        return ep;
    }

    public static final Set<String> DISCOUNT_REASONS = Set.of("STAFF", "SENIOR_CITIZEN", "HARDSHIP", "MANAGEMENT",
            "SERVICE_RECOVERY");
    public static final Set<String> DISCOUNT_SCOPES = Set.of("BILL", "CONSULTATION", "LAB", "RADIOLOGY",
            "CARDIOLOGY", "PHARMACY", "PROCEDURE", "OT", "NURSING");
    /** Above this share of the bill a discount is refused outright, whoever would approve it. */
    public static final BigDecimal MAX_DISCOUNT_PCT = new BigDecimal("50");

    /** Maker: billing asks for a discount. Nothing changes on the bill until a manager approves it. */
    @Transactional
    public Model.Discount requestDiscount(String encounterNo, String scope, String kind, BigDecimal value,
            String reasonType, String reason, String by) {
        Encounter e = lockOpen(encounterNo);
        if (his.coverage(e.id()).isPresent()) {
            throw new HisException("This patient has a payer: its tariff is already negotiated, so no discount.");
        }
        if (!DISCOUNT_SCOPES.contains(scope) || !Set.of("PERCENT", "AMOUNT").contains(kind)
                || !DISCOUNT_REASONS.contains(reasonType)) {
            throw new HisException("Choose what to discount, how, and why.");
        }
        BigDecimal v = money(value);
        if ("PERCENT".equals(kind) && v.compareTo(MAX_DISCOUNT_PCT) > 0) {
            throw new HisException("A discount above " + MAX_DISCOUNT_PCT.toPlainString() + "% is not allowed.");
        }
        if (his.discounts(e.id()).stream().anyMatch(d -> "REQUESTED".equals(d.status()))) {
            throw new HisException("A discount on " + e.encounterNo() + " is already waiting for approval.");
        }
        Model.Discount d = new Model.Discount(UUID.randomUUID(), e.id(), scope, kind, v, reasonType,
                required(reason, "reason"), "REQUESTED", by, clock.instant(), null, null, null);
        his.insert(d);
        return d;
    }

    /** Checker: a manager approves or rejects. The person who asked can never approve their own request. */
    @Transactional
    public Model.Discount decideDiscount(UUID discountId, boolean approve, String remarks, String by) {
        Model.Discount d = his.lockDiscount(discountId).orElseThrow(() -> new HisException("No such discount."));
        Encounter e = his.lockEncounter(d.encounterId()).orElseThrow();
        if (!"REQUESTED".equals(d.status())) {
            throw new HisException("That discount was already " + d.status().toLowerCase() + ".");
        }
        if (d.requestedBy().equals(by)) {
            throw new HisException("You asked for this discount, so someone else must approve it.");
        }
        if (!e.isOpen()) {
            throw new HisException(e.encounterNo() + " is already billed; a discount now needs a credit note.");
        }
        if (!approve && (remarks == null || remarks.isBlank())) {
            throw new HisException("Say why the discount is rejected.");
        }
        his.decideDiscount(d.id(), approve ? "APPROVED" : "REJECTED", by, remarks, clock.instant());
        return his.lockDiscount(d.id()).orElseThrow();
    }

    // ------------------------------------------------------------------ money

    public Account account(UUID encounterId) {
        Encounter enc = his.encounter(encounterId).orElseThrow();
        BigDecimal charges = his.bindingInvoice(encounterId).map(Invoice::gross)
                .orElseGet(() -> BillComposer.total(billLines(enc)));
        BigDecimal payerShare = BigDecimal.ZERO;
        boolean estimated = false;
        java.util.Optional<Invoice> binding = his.bindingInvoice(encounterId);
        if (binding.isPresent()) {
            BigDecimal recovered = his.claimOf(encounterId).map(Claim::recoveredFromPatient).orElse(BigDecimal.ZERO);
            payerShare = binding.get().payerAmount().subtract(recovered);
        } else {
            java.util.Optional<Coverage> cov = his.coverage(encounterId);
            if (cov.isPresent()) {
                Encounter e = his.encounter(encounterId).orElseThrow();
                payerShare = payerCap(e, cov.get()).min(charges);
                estimated = true;
            }
        }
        return new Account(charges, his.receiptsTotal(encounterId, "ADVANCE"),
                his.receiptsTotal(encounterId, "PAYMENT"), his.receiptsTotal(encounterId, "REFUND"),
                his.pendingOnline(encounterId), payerShare, estimated);
    }

    // ------------------------------------------------------------------ insurance / corporate (cashless)

    /**
     * Records the policy or employer letter. The encounter moves to the payer's negotiated tariff and the charges
     * posted so far are re-priced (every charge on one bill must be at one tariff).
     */
    @Transactional
    public Coverage attachCoverage(String encounterNo, String payerCode, String policyNo, String memberId,
            BigDecimal sumInsured, BigDecimal copayPct, BigDecimal roomRentLimit, String by) {
        Encounter e = lockOpen(encounterNo);
        if (his.coverage(e.id()).isPresent()) {
            throw new HisException(e.encounterNo() + " already has a payer.");
        }
        if (his.discounts(e.id()).stream().anyMatch(d -> !"REJECTED".equals(d.status()))) {
            throw new HisException(e.encounterNo() + " has a hospital discount; a payer's negotiated tariff replaces it. "
                    + "Ask a manager to reject the discount first.");
        }
        Payer payer = his.payer(payerCode).filter(Payer::active)
                .orElseThrow(() -> new HisException("Choose an insurer or employer."));
        BigDecimal copay = copayPct == null ? BigDecimal.ZERO : copayPct;
        if (copay.signum() < 0 || copay.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw new HisException("Co-pay is a percentage from 0 to 100.");
        }
        if (roomRentLimit != null && roomRentLimit.signum() <= 0) {
            throw new HisException("Leave the room-rent limit empty for no limit.");
        }
        Instant now = clock.instant();
        Coverage c = new Coverage(e.id(), payer.code(), required(policyNo, payer.isInsurer() ? "policy number"
                : "employer authorisation letter number"), required(memberId, payer.isInsurer() ? "member id"
                : "employee id"), amount(sumInsured), copay.setScale(2, RoundingMode.HALF_UP),
                roomRentLimit == null ? null : amount(roomRentLimit), by, now);
        his.insert(c);
        his.ratePlan(e.id(), payer.ratePlan(), now);
        Encounter repriced = his.encounter(e.id()).orElseThrow();
        for (Charge ch : his.charges(e.id(), false)) {
            ServiceItem s = his.service(ch.serviceCode()).orElseThrow();
            if (!s.variablePrice()) {
                BigDecimal rate = rate(repriced, s);
                his.reprice(ch.id(), rate, rate.multiply(ch.quantity()).setScale(2, RoundingMode.HALF_UP));
            }
        }
        return c;
    }

    /** Asks the TPA to guarantee an amount (the first time) or more (an enhancement, when the stay costs more). */
    @Transactional
    public Preauth requestPreauth(String encounterNo, BigDecimal amount, String diagnosis, String by) {
        Encounter e = lockOpen(encounterNo);
        Coverage cov = his.coverage(e.id()).orElseThrow(() -> new HisException("Attach the insurance policy first."));
        if (!his.payer(cov.payerCode()).orElseThrow().isInsurer()) {
            throw new HisException("An employer pays within its credit limit; no pre-authorisation is needed.");
        }
        List<Preauth> earlier = his.preauths(e.id());
        if (earlier.stream().anyMatch(Preauth::isOpen)) {
            throw new HisException("A request is already with the TPA. Record its answer first.");
        }
        boolean approvedBefore = earlier.stream().anyMatch(p -> "APPROVED".equals(p.status()));
        Preauth p = new Preauth(UUID.randomUUID(), number("PA", "preauth_seq"), e.id(),
                approvedBefore ? "ENHANCEMENT" : "INITIAL", amount(amount), required(diagnosis, "diagnosis"),
                "REQUESTED", null, null, null, by, clock.instant(), null, null);
        his.insert(p);
        return p;
    }

    /** Records the TPA's answer (from its portal or email). It may approve less than asked, query, or deny. */
    @Transactional
    public Preauth decidePreauth(String preauthNo, String decision, BigDecimal approved, String tpaReference,
            String remarks, String by) {
        Preauth p = his.preauthByNo(preauthNo).orElseThrow(() -> new HisException("No pre-authorisation " + preauthNo));
        his.lockEncounter(p.encounterId());
        if (!p.isOpen()) {
            throw new HisException(preauthNo + " is already " + p.status() + ".");
        }
        BigDecimal ok = null;
        switch (decision) {
            case "APPROVED" -> {
                ok = amount(approved);
                if (ok.compareTo(p.requestedAmount()) > 0) {
                    throw new HisException("The TPA cannot approve more than was asked (" + p.requestedAmount() + ").");
                }
                required(tpaReference, "TPA approval reference");
            }
            case "QUERY", "DENIED" -> required(remarks, "TPA's remarks");
            default -> throw new HisException("Unknown decision " + decision);
        }
        his.decide(p.id(), decision, ok, blankToNull(tpaReference), blankToNull(remarks), by, clock.instant());
        return his.preauthByNo(preauthNo).orElseThrow();
    }

    /**
     * Records what the payer paid against a claim. The payer may deduct TDS (tax, claimed back by the hospital
     * from the tax department, so not a loss) and disallow items; a disallowance is written off or billed to the
     * patient, which reopens the patient's account.
     */
    @Transactional
    public Claim settleClaim(String claimNo, BigDecimal settled, BigDecimal tds, String utr, String action,
            String remarks, String by) {
        Claim c = his.claimByNo(claimNo).orElseThrow(() -> new HisException("No claim " + claimNo));
        his.lockEncounter(c.encounterId());
        c = his.lockClaim(c.id()).orElseThrow();
        if (!"SUBMITTED".equals(c.status())) {
            throw new HisException(claimNo + " is already " + c.status() + ".");
        }
        BigDecimal paid = money(settled);
        BigDecimal tax = money(tds);
        BigDecimal disallowed = c.claimAmount().subtract(paid).subtract(tax);
        if (disallowed.signum() < 0) {
            throw new HisException("Settled + TDS is more than the claim (" + c.claimAmount() + ").");
        }
        if (paid.signum() > 0) {
            required(utr, "bank transfer reference (UTR)");
        }
        String act = null;
        if (disallowed.signum() > 0) {
            if (!"WRITE_OFF".equals(action) && !"BILL_PATIENT".equals(action)) {
                throw new HisException(disallowed + " INR was disallowed: write it off or bill the patient.");
            }
            act = action;
            required(remarks, "reason the payer gave for the disallowance");
        }
        String status = disallowed.signum() == 0 ? "SETTLED"
                : paid.add(tax).signum() == 0 ? "REJECTED" : "PARTLY_SETTLED";
        his.settleClaim(c.id(), status, paid, tax, disallowed, act, blankToNull(utr), blankToNull(remarks), by,
                clock.instant());
        settle(c.encounterId());
        return his.claimByNo(claimNo).orElseThrow();
    }

    /**
     * Asks HPG for a payment link: an advance deposit for an admitted patient, or what is still owed on the bill.
     * The link is an ordinary billing "bill" (outbox, Idempotency-Key, webhooks); bill_links ties it here.
     */
    @Transactional
    public Bill requestOnline(String encounterNo, String purpose, BigDecimal amount, String by) {
        Encounter e = his.lockEncounter(encounter(encounterNo).id()).orElseThrow();
        Patient p = his.patient(e.patientId()).orElseThrow();
        BigDecimal amt = amount(amount);
        Invoice binding = null;
        String description;
        if ("ADVANCE".equals(purpose)) {
            if (!e.isIp() || !"ADMITTED".equals(e.status())) {
                throw new HisException("An advance is taken from an admitted patient.");
            }
            description = "Advance deposit, admission " + e.encounterNo();
        } else if ("BILL_PAYMENT".equals(purpose)) {
            binding = his.bindingInvoice(e.id())
                    .orElseThrow(() -> new HisException("Make the bill first; then the patient pays what is owed."));
            BigDecimal due = account(e.id()).balance().subtract(his.pendingOnline(e.id()));
            if (amt.compareTo(due) > 0) {
                throw new HisException(due.signum() <= 0 ? "Nothing more is owed (or a payment link is still open)."
                        : "At most " + due.setScale(2) + " INR is still owed after open payment links.");
            }
            description = "Bill " + binding.invoiceNo() + ", " + e.encounterNo();
        } else {
            throw new HisException("Unknown purpose " + purpose);
        }
        Bill link = billService.create(new NewBill(p.name(), p.email(), p.phone(),
                description + " (UHID " + p.uhid() + ")", amt));
        his.link(link.id(), purpose, e.id(), binding == null ? null : binding.id());
        return link;
    }

    /** Money taken at the cash counter (cash, card on the hospital's POS, UPI QR). Receipted at once. */
    @Transactional
    public Receipt collectAtCounter(String encounterNo, String kind, String mode, BigDecimal amount, String reference,
            String by) {
        Encounter e = his.lockEncounter(encounter(encounterNo).id()).orElseThrow();
        BigDecimal amt = amount(amount);
        mode(mode, reference);
        UUID invoiceId = null;
        if ("ADVANCE".equals(kind)) {
            if (!e.isIp() || !"ADMITTED".equals(e.status())) {
                throw new HisException("An advance is taken from an admitted patient.");
            }
        } else if ("PAYMENT".equals(kind)) {
            Invoice binding = his.bindingInvoice(e.id())
                    .orElseThrow(() -> new HisException("Make the bill first; then the patient pays what is owed."));
            invoiceId = binding.id();
            BigDecimal due = account(e.id()).balance().subtract(his.pendingOnline(e.id()));
            if (amt.compareTo(due) > 0) {
                throw new HisException(due.signum() <= 0
                        ? "Nothing more is owed, or a payment link for the rest is still open (it could still be paid)."
                        : "At most " + due.setScale(2) + " INR is owed after open payment links.");
            }
        } else {
            throw new HisException("Unknown receipt kind " + kind);
        }
        Receipt r = receipt(e, invoiceId, kind, mode, amt, null, null, blankToNull(reference), by);
        settle(e.id());
        return r;
    }

    /**
     * Gives back what the patient paid in excess, through HPG, against the online payments of this encounter
     * (largest refundable first). Whatever cannot go back online must be refunded at the counter.
     */
    @Transactional
    public List<Refund> refundExcessOnline(String encounterNo, String reason, String by) {
        Encounter e = his.lockEncounter(encounter(encounterNo).id()).orElseThrow();
        BigDecimal excess = excess(e);
        if (excess.signum() <= 0) {
            throw new HisException("Nothing is owed to the patient (refunds already on their way are counted).");
        }
        record Source(String billNo, BigDecimal left) {
        }
        List<Source> sources = new ArrayList<>();
        for (HisRepository.LinkView l : his.links(e.id())) {
            Bill b = bills.find(l.billId()).orElseThrow();
            if (b.status().isPaid()) {
                BigDecimal left = b.amount().subtract(bills.refundsNotFailed(b.id()));
                if (left.signum() > 0) {
                    sources.add(new Source(b.billNo(), left));
                }
            }
        }
        sources.sort(Comparator.comparing(Source::left).reversed());
        List<Refund> refunds = new ArrayList<>();
        String why = required(reason, "reason") + " (" + e.encounterNo() + ")";
        for (Source s : sources) {
            if (excess.signum() <= 0) {
                break;
            }
            BigDecimal part = s.left().min(excess);
            refunds.add(billService.requestRefund(s.billNo(), part, why));
            excess = excess.subtract(part);
        }
        if (refunds.isEmpty()) {
            throw new HisException("This patient paid nothing online that can be refunded; refund at the counter.");
        }
        return refunds;
    }

    /** Pays back excess at the counter, with a refund voucher. */
    @Transactional
    public Receipt refundAtCounter(String encounterNo, String mode, BigDecimal amount, String reference, String by) {
        Encounter e = his.lockEncounter(encounter(encounterNo).id()).orElseThrow();
        BigDecimal amt = amount(amount);
        mode(mode, reference);
        BigDecimal excess = excess(e);
        if (amt.compareTo(excess) > 0) {
            throw new HisException(excess.signum() <= 0 ? "Nothing is owed to the patient."
                    : "At most " + excess.setScale(2) + " INR is owed to the patient (refunds on their way counted).");
        }
        Receipt r = receipt(e, his.bindingInvoice(e.id()).map(Invoice::id).orElse(null), "REFUND", mode, amt, null,
                null, blankToNull(reference), by);
        settle(e.id());
        return r;
    }

    // ------------------------------------------------------------------ HPG money events (same transaction)

    @EventListener
    public void onLinkPaid(MoneyEvents.LinkPaid event) {
        his.linkOf(event.billId()).ifPresent(link -> {
            Encounter e = his.lockEncounter(link.encounterId()).orElseThrow();
            if (his.receiptForBill(event.billId())) {
                return;
            }
            Bill b = bills.find(event.billId()).orElseThrow();
            String kind = "ADVANCE".equals(link.purpose()) ? "ADVANCE" : "PAYMENT";
            receipt(e, link.invoiceId(), kind, "ONLINE", b.amount(), b.id(), null,
                    event.hpgPaymentId() == null ? b.billNo() : event.hpgPaymentId().toString(), "HPG");
            settle(e.id());
        });
    }

    @EventListener
    public void onRefundCompleted(MoneyEvents.RefundCompleted event) {
        his.linkOf(event.billId()).ifPresent(link -> {
            Encounter e = his.lockEncounter(link.encounterId()).orElseThrow();
            if (his.receiptForRefund(event.refundId())) {
                return;
            }
            Refund r = bills.refunds(event.billId()).stream().filter(x -> x.id().equals(event.refundId()))
                    .findFirst().orElseThrow();
            receipt(e, his.bindingInvoice(e.id()).map(Invoice::id).orElse(null), "REFUND", "ONLINE", r.amount(),
                    null, r.id(), r.hpgRefundId() == null ? null : r.hpgRefundId().toString(), "HPG");
            settle(e.id());
        });
    }

    @EventListener
    public void onLinkClosed(MoneyEvents.LinkClosed event) {
        his.linkOf(event.billId()).ifPresent(link -> {
            his.lockEncounter(link.encounterId());
            settle(link.encounterId());
        });
    }

    /**
     * After any money movement: the binding bill is UNPAID (patient owes), REFUND_DUE (hospital owes) or SETTLED,
     * and the encounter follows. Late money (a link paid after the counter collected) reopens it as REFUND_DUE.
     */
    void settle(UUID encounterId) {
        Encounter e = his.encounter(encounterId).orElseThrow();
        his.bindingInvoice(encounterId).ifPresent(inv -> {
            BigDecimal balance = account(encounterId).balance();
            String status = balance.signum() > 0 ? "UNPAID" : balance.signum() < 0 ? "REFUND_DUE" : "SETTLED";
            if (!status.equals(inv.status())) {
                his.invoiceStatus(inv.id(), status);
            }
            String closed = e.isIp() ? "DISCHARGED" : "BILLED";
            String encounterStatus = "SETTLED".equals(status) ? "SETTLED" : closed;
            if (!encounterStatus.equals(e.status())) {
                his.updateStatus(e.id(), encounterStatus, null, clock.instant());
            }
        });
    }

    /** What the hospital owes the patient, less refunds already on their way. */
    public BigDecimal excess(Encounter e) {
        return account(e.id()).balance().negate().subtract(his.refundsInFlight(e.id()));
    }

    // ------------------------------------------------------------------ helpers

    private Encounter newEncounter(Patient p, String type, String department, String doctor, String room, String bed) {
        Instant now = clock.instant();
        Encounter e = new Encounter(UUID.randomUUID(), number(type, "encounter_seq"), p.id(), type, department,
                doctor, room, bed, "CASH", "IP".equals(type) ? "ADMITTED" : "OPEN", now, null, now);
        his.insert(e);
        return e;
    }

    private Encounter lockOpen(String encounterNo) {
        Encounter e = his.lockEncounter(encounter(encounterNo).id()).orElseThrow();
        if (!e.isOpen()) {
            throw new HisException(e.encounterNo() + " is " + e.status() + ": its charges are closed.");
        }
        return e;
    }

    private java.util.Optional<Long> charge(Encounter e, String code, BigDecimal qty, BigDecimal enteredAmount,
            String note, LocalDate date, String source, String by, Instant now) {
        ServiceItem s = his.service(code).filter(ServiceItem::active)
                .orElseThrow(() -> new HisException("Unknown service " + code));
        BigDecimal rate;
        if (s.variablePrice()) {
            rate = amount(enteredAmount).divide(qty, 2, RoundingMode.HALF_UP);
        } else {
            rate = rate(e, s);
        }
        BigDecimal total = s.variablePrice() ? amount(enteredAmount) : rate.multiply(qty).setScale(2, RoundingMode.HALF_UP);
        String description = s.name() + (note == null || note.isBlank() ? "" : " - " + note.trim());
        return his.insertCharge(e.id(), code, description, qty, rate, total, date, source, by, now);
    }

    /** The rate on the encounter's tariff, falling back to the hospital's standard (cash) rate. */
    private BigDecimal rate(Encounter e, ServiceItem s) {
        return his.rate(s.code(), e.ratePlan(), e.roomCategory())
                .or(() -> his.rate(s.code(), "CASH", e.roomCategory()))
                .orElseThrow(() -> new HisException("No tariff for " + s.name()
                        + (e.roomCategory() == null ? "" : " in " + e.roomCategory())));
    }

    private static BigDecimal money(BigDecimal a) {
        if (a == null) {
            return BigDecimal.ZERO.setScale(2);
        }
        if (a.signum() < 0 || a.scale() > 2) {
            throw new HisException("Amounts are zero or more, with at most 2 decimals.");
        }
        return a.setScale(2, RoundingMode.UNNECESSARY);
    }

    private Receipt receipt(Encounter e, UUID invoiceId, String kind, String mode, BigDecimal amount, UUID billId,
            UUID refundId, String reference, String by) {
        // Counter money goes into the cashier's open shift. FOR SHARE: a close of that shift (FOR UPDATE) waits for
        // this receipt, so a receipt can never land in a shift that is being counted.
        UUID shiftId = "ONLINE".equals(mode) ? null : shifts.lockOpenShared(by).map(Model.Shift::id)
                .orElseThrow(() -> new HisException("Open your cash shift first (Cash shift page): counter money "
                        + "belongs to a shift."));
        Receipt r = new Receipt(UUID.randomUUID(), number("REFUND".equals(kind) ? "RFV" : "RCT", "receipt_seq"),
                e.patientId(), e.id(), invoiceId, kind, mode, amount, billId, refundId, reference, by, clock.instant(),
                shiftId);
        his.insert(r);
        return r;
    }

    private String number(String prefix, String sequence) {
        return prefix + "-" + today().getYear() + "-" + String.format("%06d", his.next(sequence));
    }

    private LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), properties.zone());
    }

    private static BigDecimal amount(BigDecimal a) {
        if (a == null || a.compareTo(BigDecimal.ONE) < 0 || a.scale() > 2 || a.compareTo(new BigDecimal("10000000")) > 0) {
            throw new HisException("Enter an amount from 1.00 to 1,00,00,000.00 INR with at most 2 decimals.");
        }
        return a.setScale(2, RoundingMode.UNNECESSARY);
    }

    private static void mode(String mode, String reference) {
        if (!COUNTER_MODES.contains(mode)) {
            throw new HisException("Choose cash, card or UPI.");
        }
        if (!"CASH".equals(mode) && (reference == null || reference.isBlank())) {
            throw new HisException("Enter the " + ("CARD".equals(mode) ? "card approval code" : "UPI reference")
                    + " from the slip.");
        }
    }

    private static String required(String v, String what) {
        if (v == null || v.isBlank()) {
            throw new HisException("Enter the " + what + ".");
        }
        return v.trim();
    }

    private static String labelRoom(String room) {
        return room == null ? null : room.replace('_', '-').toLowerCase();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}

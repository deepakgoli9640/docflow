package com.cityhospital.billing.web;

import com.cityhospital.billing.bill.Bill;
import com.cityhospital.billing.bill.BillRepository;
import com.cityhospital.billing.bill.BillService;
import com.cityhospital.billing.bill.BillStatus;
import com.cityhospital.billing.bill.BillingException;
import com.cityhospital.billing.bill.NewBill;
import com.cityhospital.billing.config.BillingProperties;
import com.cityhospital.billing.fault.Fault;
import com.cityhospital.billing.fault.FaultSwitches;
import com.cityhospital.billing.hpg.ConnectionService;
import com.cityhospital.billing.hpg.ConnectionStore;
import com.cityhospital.billing.hpg.HpgCallException;
import com.cityhospital.billing.hpg.HpgHttp;
import com.cityhospital.billing.outbox.Dispatcher;
import com.cityhospital.billing.outbox.OutboundRequest;
import com.cityhospital.billing.outbox.OutboxRepository;
import com.cityhospital.billing.recon.ReconRepository;
import com.cityhospital.billing.recon.ReconciliationService;
import com.cityhospital.billing.sync.StatusPoller;
import com.cityhospital.billing.webhook.WebhookRepository;
import jakarta.validation.Valid;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** The billing desk (server-rendered pages). */
@Controller
public class DeskController {

    private final BillService billService;
    private final BillRepository bills;
    private final OutboxRepository outbox;
    private final Dispatcher dispatcher;
    private final StatusPoller poller;
    private final WebhookRepository webhooks;
    private final ReconciliationService reconciliation;
    private final ReconRepository recon;
    private final ConnectionStore connections;
    private final ConnectionService connectionService;
    private final FaultSwitches faults;
    private final HpgHttp http;
    private final BillingProperties properties;
    private final Clock clock;

    public DeskController(BillService billService, BillRepository bills, OutboxRepository outbox, Dispatcher dispatcher,
            StatusPoller poller, WebhookRepository webhooks, ReconciliationService reconciliation, ReconRepository recon,
            ConnectionStore connections, ConnectionService connectionService, FaultSwitches faults, HpgHttp http,
            BillingProperties properties, Clock clock) {
        this.billService = billService;
        this.bills = bills;
        this.outbox = outbox;
        this.dispatcher = dispatcher;
        this.poller = poller;
        this.webhooks = webhooks;
        this.reconciliation = reconciliation;
        this.recon = recon;
        this.connections = connections;
        this.connectionService = connectionService;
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

    @GetMapping("/login")
    String login() {
        return "login";
    }

    @GetMapping("/")
    String home() {
        return "redirect:/patients";
    }

    // ------------------------------------------------------------------ bills

    @GetMapping("/bills")
    String bills(@RequestParam(required = false) BillStatus status, @RequestParam(required = false) String q, Model model) {
        if (!model.containsAttribute("newBill")) {
            model.addAttribute("newBill", new NewBill("", "", "", "Consultation and lab tests", new BigDecimal("1500.00")));
        }
        model.addAttribute("bills", bills.list(status, q, 200));
        model.addAttribute("counts", bills.countByStatus());
        model.addAttribute("statuses", BillStatus.values());
        model.addAttribute("status", status);
        model.addAttribute("q", q);
        return "bills";
    }

    @PostMapping("/bills")
    String create(@Valid @ModelAttribute("newBill") NewBill newBill, BindingResult errors, RedirectAttributes flash,
            Model model) {
        if (errors.hasErrors()) {
            return bills(null, null, model);
        }
        Bill bill = billService.create(newBill);
        dispatcher.kick();
        flash.addFlashAttribute("msg", "Bill " + bill.billNo() + " saved. Its payment request is on its way to HPG.");
        return "redirect:/bills/" + bill.billNo();
    }

    @GetMapping("/bills/{billNo}")
    String bill(@PathVariable String billNo, Model model) {
        Bill bill = billService.get(billNo);
        model.addAttribute("bill", bill);
        model.addAttribute("history", bills.history(bill.id()));
        model.addAttribute("refunds", bills.refunds(bill.id()));
        model.addAttribute("requests", outbox.forBill(bill.id()).stream()
                .map(r -> new BillView(r, outbox.attempts(r.id()), bill.billNo())).toList());
        model.addAttribute("deliveries", bill.hpgPaymentId() == null ? List.of()
                : webhooks.forPayment(bill.hpgPaymentId().toString(), 50));
        model.addAttribute("canRequestAgain", BillStatus.CAN_REQUEST_AGAIN.contains(bill.status()));
        model.addAttribute("refundable", bill.amount().subtract(bills.refundsNotFailed(bill.id())));
        return "bill";
    }

    @PostMapping("/bills/{billNo}/request-again")
    String requestAgain(@PathVariable String billNo, RedirectAttributes flash) {
        return act(billNo, flash, () -> {
            billService.requestPaymentAgain(billNo);
            dispatcher.kick();
            return "New payment requested with a new Idempotency-Key.";
        });
    }

    @PostMapping("/bills/{billNo}/refunds")
    String refund(@PathVariable String billNo, @RequestParam BigDecimal amount, @RequestParam String reason,
            RedirectAttributes flash) {
        return act(billNo, flash, () -> {
            if (reason == null || reason.isBlank()) {
                throw new BillingException("Give a reason for the refund.");
            }
            billService.requestRefund(billNo, amount, reason);
            dispatcher.kick();
            return "Refund requested. It is on its way to HPG.";
        });
    }

    @PostMapping("/bills/{billNo}/sync")
    String sync(@PathVariable String billNo, RedirectAttributes flash) {
        return act(billNo, flash, () -> poller.syncBill(billService.get(billNo), "USER"));
    }

    // ------------------------------------------------------------------ outbox

    @GetMapping("/outbox")
    String outbox(@RequestParam(required = false) String status, Model model) {
        List<OutboundRequest> recent = outbox.recent(status == null || status.isBlank() ? null : status, 200);
        Map<UUID, String> billNos = recent.stream().map(OutboundRequest::billId).distinct()
                .collect(Collectors.toMap(id -> id, id -> bills.find(id).map(Bill::billNo).orElse("?")));
        model.addAttribute("requests", recent.stream()
                .map(r -> new BillView(r, outbox.attempts(r.id()), billNos.get(r.billId()))).toList());
        model.addAttribute("counts", outbox.countByStatus());
        model.addAttribute("status", status);
        return "outbox";
    }

    @PostMapping("/outbox/{id}/retry")
    String retry(@PathVariable UUID id, RedirectAttributes flash) {
        OutboundRequest r = outbox.find(id).orElseThrow();
        if (outbox.retryNow(id, clock.instant())) {
            if (r.refundId() == null) {
                billService.requeued(r.billId(), r.idempotencyKey());
            }
            dispatcher.kick();
            flash.addFlashAttribute("msg", "Sent again with the same Idempotency-Key " + r.idempotencyKey()
                    + ". If HPG already has it, it replays the answer.");
        } else {
            flash.addFlashAttribute("err", "Only a FAILED request can be retried.");
        }
        return "redirect:/outbox";
    }

    // ------------------------------------------------------------------ webhooks & reconciliation

    @GetMapping("/webhooks")
    String webhookLog(Model model) {
        model.addAttribute("deliveries", webhooks.recent(200));
        return "webhooks";
    }

    @GetMapping("/reconciliation")
    String reconciliation(@RequestParam(required = false) UUID run, Model model) {
        List<ReconRepository.Run> runs = recon.runs(30);
        UUID selected = run != null ? run : runs.isEmpty() ? null : runs.getFirst().id();
        model.addAttribute("runs", runs);
        model.addAttribute("selected", selected == null ? null : recon.run(selected).orElse(null));
        model.addAttribute("items", selected == null ? List.of() : recon.items(selected));
        return "reconciliation";
    }

    @PostMapping("/reconciliation/run")
    String runReconciliation(@RequestParam(defaultValue = "24") int hours, RedirectAttributes flash) {
        UUID id = reconciliation.lastHours(Math.max(1, Math.min(hours, 24 * 31)));
        flash.addFlashAttribute("msg", "Reconciliation finished.");
        return "redirect:/reconciliation?run=" + id;
    }

    // ------------------------------------------------------------------ settings

    @GetMapping("/settings")
    String settings(Model model) {
        model.addAttribute("faultList", EnumSet.allOf(Fault.class));
        model.addAttribute("defaultBaseUrl", properties.hpgBaseUrl());
        model.addAttribute("webhookUrl", properties.webhookUrl());
        return "settings";
    }

    @PostMapping("/settings/connection")
    String saveConnection(@RequestParam String baseUrl, @RequestParam String keyId,
            @RequestParam(required = false) String keySecret, @RequestParam(required = false) String webhookSecret,
            RedirectAttributes flash) {
        try {
            connectionService.save(baseUrl, keyId, keySecret, webhookSecret);
            flash.addFlashAttribute("msg", "Saved. " + connectionService.test());
        } catch (IllegalArgumentException | IllegalStateException | HpgCallException e) {
            flash.addFlashAttribute("err", e.getMessage());
        }
        return "redirect:/settings";
    }

    @PostMapping("/settings/test")
    String test(RedirectAttributes flash) {
        return settingsAction(flash, connectionService::test);
    }

    @PostMapping("/settings/register-webhook")
    String registerWebhook(RedirectAttributes flash) {
        return settingsAction(flash, connectionService::registerWebhook);
    }

    @PostMapping("/settings/faults")
    String faults(@RequestParam(required = false) List<Fault> on, RedirectAttributes flash) {
        for (Fault f : Fault.values()) {
            faults.set(f, on != null && on.contains(f));
        }
        flash.addFlashAttribute("msg", faults.active().isEmpty() ? "All fault switches are off."
                : "Active fault switches: " + faults.active());
        return "redirect:/settings#faults";
    }

    private String settingsAction(RedirectAttributes flash, Supplier<String> action) {
        try {
            flash.addFlashAttribute("msg", action.get());
        } catch (IllegalStateException | HpgCallException e) {
            flash.addFlashAttribute("err", e.getMessage());
        }
        return "redirect:/settings";
    }

    private String act(String billNo, RedirectAttributes flash, Supplier<String> action) {
        try {
            flash.addFlashAttribute("msg", action.get());
        } catch (BillingException | HpgCallException e) {
            flash.addFlashAttribute("err", e.getMessage());
        }
        return "redirect:/bills/" + billNo;
    }
}

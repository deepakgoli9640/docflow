package com.cityhospital.billing.web;

import com.cityhospital.billing.bill.Bill;
import com.cityhospital.billing.bill.BillRepository;
import com.cityhospital.billing.bill.BillService;
import com.cityhospital.billing.bill.BillingException;
import com.cityhospital.billing.bill.NewBill;
import com.cityhospital.billing.fault.Fault;
import com.cityhospital.billing.fault.FaultSwitches;
import com.cityhospital.billing.hpg.ConnectionService;
import com.cityhospital.billing.hpg.HpgCallException;
import com.cityhospital.billing.outbox.Dispatcher;
import com.cityhospital.billing.outbox.OutboxRepository;
import com.cityhospital.billing.recon.ReconRepository;
import com.cityhospital.billing.recon.ReconciliationService;
import com.cityhospital.billing.sync.StatusPoller;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** The same actions as the desk, as JSON, for scripts and tests (HTTP Basic). */
@RestController
@RequestMapping("/api")
public class ApiController {

    public record ConnectionRequest(String baseUrl, String keyId, String keySecret, String webhookSecret) {
    }

    public record RefundRequest(BigDecimal amount, String reason) {
    }

    private final BillService billService;
    private final BillRepository bills;
    private final OutboxRepository outbox;
    private final Dispatcher dispatcher;
    private final StatusPoller poller;
    private final ConnectionService connections;
    private final FaultSwitches faults;
    private final ReconciliationService reconciliation;
    private final ReconRepository recon;

    public ApiController(BillService billService, BillRepository bills, OutboxRepository outbox, Dispatcher dispatcher,
            StatusPoller poller, ConnectionService connections, FaultSwitches faults,
            ReconciliationService reconciliation, ReconRepository recon) {
        this.billService = billService;
        this.bills = bills;
        this.outbox = outbox;
        this.dispatcher = dispatcher;
        this.poller = poller;
        this.connections = connections;
        this.faults = faults;
        this.reconciliation = reconciliation;
        this.recon = recon;
    }

    @PostMapping("/connection")
    Map<String, String> connect(@RequestBody ConnectionRequest r) {
        connections.save(r.baseUrl(), r.keyId(), r.keySecret(), r.webhookSecret());
        return Map.of("result", connections.test());
    }

    @PostMapping("/connection/webhook")
    Map<String, String> registerWebhook() {
        return Map.of("result", connections.registerWebhook());
    }

    @PostMapping("/bills")
    ResponseEntity<Map<String, Object>> create(@Valid @RequestBody NewBill newBill) {
        Bill bill = billService.create(newBill);
        dispatcher.kick();
        return ResponseEntity.status(HttpStatus.CREATED).body(view(bill));
    }

    @GetMapping("/bills/{billNo}")
    Map<String, Object> get(@PathVariable String billNo) {
        return view(billService.get(billNo));
    }

    @PostMapping("/bills/{billNo}/sync")
    Map<String, Object> sync(@PathVariable String billNo) {
        poller.syncBill(billService.get(billNo), "USER");
        return view(billService.get(billNo));
    }

    @PostMapping("/bills/{billNo}/request-again")
    Map<String, Object> requestAgain(@PathVariable String billNo) {
        billService.requestPaymentAgain(billNo);
        dispatcher.kick();
        return view(billService.get(billNo));
    }

    @PostMapping("/bills/{billNo}/refunds")
    Map<String, Object> refund(@PathVariable String billNo, @RequestBody RefundRequest r) {
        billService.requestRefund(billNo, r.amount(), r.reason() == null ? "" : r.reason());
        dispatcher.kick();
        return view(billService.get(billNo));
    }

    @PutMapping("/faults")
    Map<String, Object> faults(@RequestBody Map<Fault, Boolean> switches) {
        switches.forEach(faults::set);
        return Map.of("active", faults.active());
    }

    @PostMapping("/outbox/{id}/retry")
    Map<String, Object> retry(@PathVariable UUID id) {
        var r = outbox.find(id).orElseThrow(() -> new BillingException("No request " + id));
        if (!outbox.retryNow(id, java.time.Instant.now())) {
            throw new BillingException("Only a FAILED request can be retried");
        }
        if (r.refundId() == null) {
            billService.requeued(r.billId(), r.idempotencyKey());
        }
        dispatcher.kick();
        return Map.of("requeued", id, "idempotencyKey", r.idempotencyKey());
    }

    @PostMapping("/reconciliation/run")
    Map<String, Object> reconcile(@RequestParam(defaultValue = "24") int hours) {
        UUID id = reconciliation.lastHours(hours);
        return Map.of("run", recon.run(id).orElseThrow(), "items", recon.items(id));
    }

    private Map<String, Object> view(Bill bill) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bill", bill);
        m.put("refunds", bills.refunds(bill.id()));
        m.put("requests", outbox.forBill(bill.id()).stream().map(r -> {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("request", r);
            x.put("attempts", outbox.attempts(r.id()));
            return x;
        }).toList());
        m.put("history", bills.history(bill.id()));
        return m;
    }

    @ExceptionHandler({BillingException.class, IllegalArgumentException.class})
    ProblemDetail badRequest(RuntimeException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_ENTITY, e.getMessage());
    }

    @ExceptionHandler({HpgCallException.class, IllegalStateException.class})
    ProblemDetail upstream(RuntimeException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY, e.getMessage());
    }
}

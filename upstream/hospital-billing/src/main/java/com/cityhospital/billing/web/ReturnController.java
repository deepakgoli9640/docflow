package com.cityhospital.billing.web;

import com.cityhospital.billing.bill.Bill;
import com.cityhospital.billing.bill.BillRepository;
import com.cityhospital.billing.hpg.HpgCallException;
import com.cityhospital.billing.sync.StatusPoller;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.Optional;

/**
 * Where HPG sends the patient after checkout. The redirect itself proves nothing (anyone can open this
 * URL), so the page asks HPG for the real status before showing it.
 */
@Controller
public class ReturnController {

    private final BillRepository bills;
    private final StatusPoller poller;

    public ReturnController(BillRepository bills, StatusPoller poller) {
        this.bills = bills;
        this.poller = poller;
    }

    @GetMapping("/payments/return")
    String back(@RequestParam(required = false) String bill, Model model) {
        Optional<Bill> b = bill == null ? Optional.empty() : bills.findByBillNo(bill);
        if (b.isPresent()) {
            try {
                poller.syncBill(b.get(), "RETURN_PAGE");
            } catch (HpgCallException e) {
                // show what we know; the poller and webhooks will catch up
            }
            b = bills.findByBillNo(bill);
        }
        model.addAttribute("bill", b.orElse(null));
        return "return";
    }
}

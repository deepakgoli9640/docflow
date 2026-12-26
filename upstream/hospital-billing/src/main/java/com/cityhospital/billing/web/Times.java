package com.cityhospital.billing.web;

import com.cityhospital.billing.config.BillingProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/** Formats times in the hospital's zone for the pages: ${@t.of(instant)}. */
@Component("t")
public class Times {

    private final DateTimeFormatter format;
    private final DateTimeFormatter dateTime;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd MMM yyyy");

    public Times(BillingProperties properties) {
        this.format = DateTimeFormatter.ofPattern("dd MMM HH:mm:ss").withZone(properties.zone());
        this.dateTime = DateTimeFormatter.ofPattern("dd MMM yyyy, hh:mm a").withZone(properties.zone());
    }

    /** 12,34,567.00: Indian digit grouping (lakh, crore), as on hospital bills. */
    public String inr(BigDecimal amount) {
        return amount == null ? "-" : AmountInWords.grouped(amount);
    }

    /** Sum of invoice lines (a group subtotal on the bill). */
    public BigDecimal sum(java.util.List<com.cityhospital.billing.his.Model.InvoiceLine> lines) {
        return lines.stream().map(com.cityhospital.billing.his.Model.InvoiceLine::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    public String date(LocalDate d) {
        return d == null ? "-" : DATE.format(d);
    }

    public String full(Instant instant) {
        return instant == null ? "-" : dateTime.format(instant);
    }

    public String qty(BigDecimal q) {
        return q == null ? "-" : q.stripTrailingZeros().toPlainString();
    }

    public String of(Instant instant) {
        return instant == null ? "-" : format.format(instant);
    }
}

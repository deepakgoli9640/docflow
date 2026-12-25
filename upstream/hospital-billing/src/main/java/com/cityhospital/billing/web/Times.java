package com.cityhospital.billing.web;

import com.cityhospital.billing.config.BillingProperties;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.format.DateTimeFormatter;

/** Formats times in the hospital's zone for the pages: ${@t.of(instant)}. */
@Component("t")
public class Times {

    private final DateTimeFormatter format;

    public Times(BillingProperties properties) {
        this.format = DateTimeFormatter.ofPattern("dd MMM HH:mm:ss").withZone(properties.zone());
    }

    public String of(Instant instant) {
        return instant == null ? "-" : format.format(instant);
    }
}

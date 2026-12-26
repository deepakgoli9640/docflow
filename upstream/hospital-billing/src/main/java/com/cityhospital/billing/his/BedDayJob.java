package com.cityhospital.billing.his;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Posts room rent and nursing for admitted patients. Safe to run any number of times (one charge per day). */
@Component
class BedDayJob {

    private static final Logger log = LoggerFactory.getLogger(BedDayJob.class);
    private final HisService his;

    BedDayJob(HisService his) {
        this.his = his;
    }

    @Scheduled(initialDelayString = "PT20S", fixedDelayString = "PT10M")
    void run() {
        int n = his.postAllBedDays();
        if (n > 0) {
            log.info("Posted {} bed-day charges", n);
        }
    }
}

package com.hpg.sample;

import org.springframework.stereotype.Repository;

@Repository
public class OrderStore {
    private final Runnable probe;

    public OrderStore(Runnable probe) {
        this.probe = probe;
    }

    public void save(String id) {
        probe.run();
    }
}

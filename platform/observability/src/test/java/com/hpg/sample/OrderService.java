package com.hpg.sample;

import org.springframework.stereotype.Service;

@Service
public class OrderService {
    private final OrderStore store;
    private final Runnable probe;

    public OrderService(OrderStore store, Runnable probe) {
        this.store = store;
        this.probe = probe;
    }

    public void place(String id) {
        probe.run();
        if (id.equals("boom")) {
            throw new IllegalStateException("boom");
        }
        store.save(id);
    }
}

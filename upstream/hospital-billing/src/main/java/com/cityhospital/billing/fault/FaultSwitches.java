package com.cityhospital.billing.fault;

import org.springframework.stereotype.Component;

import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** In memory on purpose: a restart turns every fault off. */
@Component
public class FaultSwitches {

    private final Set<Fault> on = ConcurrentHashMap.newKeySet();

    public boolean isOn(Fault fault) {
        return on.contains(fault);
    }

    public void set(Fault fault, boolean enabled) {
        if (enabled) {
            on.add(fault);
        } else {
            on.remove(fault);
        }
    }

    public Set<Fault> active() {
        return on.isEmpty() ? EnumSet.noneOf(Fault.class) : EnumSet.copyOf(on);
    }
}

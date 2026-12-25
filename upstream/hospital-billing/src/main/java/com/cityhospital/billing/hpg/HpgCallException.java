package com.cityhospital.billing.hpg;

/** The call got no HTTP answer: HPG may or may not have done the work. */
public class HpgCallException extends RuntimeException {

    public enum Kind {
        /** Sent, but no answer in time: the outcome is UNKNOWN. Only a retry with the same key is safe. */
        TIMEOUT,
        /** Could not connect: nothing reached HPG. */
        NETWORK,
        /** Our circuit breaker refused to call: HPG has been failing, give it time. */
        CIRCUIT_OPEN,
        /** Not configured, or HPG refused our credentials. */
        NOT_CONNECTED
    }

    private final Kind kind;

    public HpgCallException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}

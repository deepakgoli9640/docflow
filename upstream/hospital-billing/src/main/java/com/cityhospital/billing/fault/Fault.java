package com.cityhospital.billing.fault;

/** Switches that make failures happen on purpose, to show why the integration is built the way it is. */
public enum Fault {
    LOSE_FIRST_RESPONSE("Lose HPG's first answer",
            "The request reaches HPG and is processed, but we throw the answer away as if the network dropped it. "
                    + "The retry sends the SAME Idempotency-Key, and HPG replays the first result instead of "
                    + "creating a second payment."),
    DOUBLE_SEND("Send every new request twice at once",
            "Like a double-click or two servers picking up the same job. Both carry the same key; HPG creates one "
                    + "payment and replays it for the other."),
    NEW_KEY_ON_RETRY("Buggy client: new key on every retry",
            "What happens WITHOUT idempotency keys done right. Combine with \"Lose HPG's first answer\": the retry "
                    + "looks like a new request, and only HPG's one-live-payment-per-bill rule "
                    + "(409 DUPLICATE_PAYMENT) stops a double charge. We then link the existing payment."),
    HPG_UNREACHABLE("HPG unreachable",
            "Every call fails to connect. Requests stay queued and retry with backoff; after a few failures the "
                    + "circuit breaker opens and we stop calling HPG for 20 s.");

    private final String label;
    private final String explanation;

    Fault(String label, String explanation) {
        this.label = label;
        this.explanation = explanation;
    }

    public String label() {
        return label;
    }

    public String explanation() {
        return explanation;
    }
}

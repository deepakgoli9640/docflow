package com.cityhospital.billing.webhook;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Public endpoint (no login): it is authenticated by the HMAC signature instead. */
@RestController
public class WebhookController {

    private final WebhookService webhooks;

    public WebhookController(WebhookService webhooks) {
        this.webhooks = webhooks;
    }

    /** The body is read as the exact text HPG signed: parsing and re-serialising it would break the HMAC. */
    @PostMapping("/hpg/webhooks")
    public ResponseEntity<String> receive(@RequestBody(required = false) String body,
            @RequestHeader(value = "X-HPG-Event-Id", required = false) String eventId,
            @RequestHeader(value = "X-HPG-Event-Type", required = false) String type,
            @RequestHeader(value = "X-HPG-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-HPG-Signature", required = false) String signature) {
        WebhookService.Outcome o = webhooks.receive(eventId, type, timestamp, signature, body == null ? "" : body);
        return ResponseEntity.status(o.httpStatus()).body(o.result());
    }
}

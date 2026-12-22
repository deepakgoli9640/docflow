package com.hpg.refund.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Why OPS rejected a refund; shown to the hospital as the refund's failure reason. */
public record RejectRefundRequest(@NotBlank @Size(max = 255) String reason) {
}

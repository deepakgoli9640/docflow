package com.hpg.refund.api;

import com.hpg.refund.api.dto.RefundResponse;
import com.hpg.refund.api.dto.RejectRefundRequest;
import com.hpg.refund.application.RefundQueryService;
import com.hpg.refund.application.RefundService;
import com.hpg.refund.domain.RefundStatus;
import com.hpg.web.paging.PageResponse;
import com.hpg.web.paging.SortValidator;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.UUID;

/** OPS only (see SecurityConfig): refunds across all merchants, and approval of those held for it. */
@RestController
@RequestMapping("/api/v1/admin/refunds")
@Tag(name = "Refunds (OPS)", description = "Refunds across merchants; approval of large refunds")
public class AdminRefundController {

    private static final Set<String> SORTABLE = Set.of("createdAt", "updatedAt", "amount", "status");

    private final RefundService refunds;
    private final RefundQueryService queries;

    public AdminRefundController(RefundService refunds, RefundQueryService queries) {
        this.refunds = refunds;
        this.queries = queries;
    }

    @GetMapping
    @Operation(summary = "OPS: refunds across merchants", description = "Filters: merchantId, paymentId, status.")
    public PageResponse<RefundResponse> list(@RequestParam(required = false) UUID merchantId,
            @RequestParam(required = false) UUID paymentId,
            @RequestParam(required = false) RefundStatus status,
            @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
        SortValidator.requireAllowed(pageable, SORTABLE);
        return PageResponse.from(queries.listAll(merchantId, paymentId, status, pageable), RefundResponse::summary);
    }

    @GetMapping("/{refundId}")
    @Operation(summary = "OPS: one refund with its status history")
    public RefundResponse get(@PathVariable UUID refundId) {
        var details = queries.getAny(refundId);
        return RefundResponse.details(details.refund(), details.history());
    }

    @PostMapping("/{refundId}/approve")
    @Operation(summary = "OPS: approve a refund waiting for approval",
            description = "Sends a PENDING_APPROVAL refund to the provider. Returns the refund with its new status "
                    + "(CREATED, PROCESSING, COMPLETED, UNKNOWN or FAILED). 409 REFUND_NOT_PENDING_APPROVAL if it "
                    + "is not waiting for approval (for example, already approved).")
    public RefundResponse approve(@PathVariable UUID refundId) {
        return RefundResponse.summary(refunds.approve(refundId));
    }

    @PostMapping("/{refundId}/reject")
    @Operation(summary = "OPS: reject a refund waiting for approval",
            description = "The refund becomes FAILED with failureCode REJECTED and the given reason; its amount is "
                    + "refundable again. Nothing is sent to the provider. 409 REFUND_NOT_PENDING_APPROVAL if it is "
                    + "not waiting for approval.")
    public RefundResponse reject(@PathVariable UUID refundId, @Valid @RequestBody RejectRefundRequest request) {
        return RefundResponse.summary(refunds.reject(refundId, request.reason().strip()));
    }
}

package com.cityhospital.billing.web;

import com.cityhospital.billing.outbox.Attempt;
import com.cityhospital.billing.outbox.OutboundRequest;

import java.util.List;

/** An outbox request together with every HTTP attempt made for it (for the bill page and the outbox page). */
public record BillView(OutboundRequest request, List<Attempt> attempts, String billNo) {
}

package com.hpg.refund.infrastructure.persistence;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** refund-service's copy of the merchant facts it needs. Written only from merchant snapshots. */
@Component
public class MerchantReplicaStore {

    private final JdbcTemplate jdbc;

    public MerchantReplicaStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record MerchantReplica(UUID merchantId, String status, int refundWindowDays, long snapshotVersion,
                                  BigDecimal refundApprovalThreshold) {

        public boolean isActive() {
            return "ACTIVE".equals(status);
        }
    }

    /** Applies a snapshot unless an equal or newer version is already stored. @return true if applied */
    public boolean upsert(UUID merchantId, String status, int refundWindowDays, long version, BigDecimal refundApprovalThreshold, Instant now) {
        return jdbc.update("""
                        INSERT INTO merchant_replica (mercha    nt_id, status, refund_window_days, snapshot_version, refund_approval_threshold, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (merchant_id) DO UPDATE
                           SET status = EXCLUDED.status, refund_window_days = EXCLUDED.refund_window_days,
                               snapshot_version = EXCLUDED.snapshot_version,
                               refund_approval_threshold = EXCLUDED.refund_approval_threshold,
                               updated_at = EXCLUDED.updated_at
                         WHERE merchant_replica.snapshot_version < EXCLUDED.snapshot_version""",
                merchantId, status, refundWindowDays, version, refundApprovalThreshold, Timestamp.from(now)) == 1;
    }

    public Optional<MerchantReplica> find(UUID merchantId) {
        return jdbc.query("SELECT merchant_id, status, refund_window_days, snapshot_version, refund_approval_threshold FROM merchant_replica WHERE merchant_id = ?",
                (rs, i) -> new MerchantReplica(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3),
                        rs.getLong(4), rs.getBigDecimal(5)),
hj
                merchantId).stream().findFirst();
    }
}

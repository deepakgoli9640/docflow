package com.cityhospital.billing.recon;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class ReconRepository {

    public record Run(UUID id, String trigger, Instant from, Instant to, Instant startedAt, Instant finishedAt,
            int checked, int matched, int fixed, int openIssues, String error) {
    }

    public record Item(String kind, String billNo, UUID hpgPaymentId, String billingValue, String hpgValue, boolean fixed,
            String note) {
    }

    private final JdbcTemplate jdbc;

    public ReconRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void start(UUID id, String trigger, Instant from, Instant to, Instant now) {
        jdbc.update("INSERT INTO recon_runs (id, trigger, from_ts, to_ts, started_at) VALUES (?,?,?,?,?)",
                id, trigger, ts(from), ts(to), ts(now));
    }

    public void finish(UUID id, int checked, int matched, int fixed, int open, String error, Instant now) {
        jdbc.update("UPDATE recon_runs SET checked = ?, matched = ?, fixed = ?, open_issues = ?, error = ?, finished_at = ? "
                + "WHERE id = ?", checked, matched, fixed, open, error, ts(now), id);
    }

    public void item(UUID runId, Item i) {
        jdbc.update("INSERT INTO recon_items (run_id, kind, bill_no, hpg_payment_id, billing_value, hpg_value, fixed, note) "
                + "VALUES (?,?,?,?,?,?,?,?)", runId, i.kind(), i.billNo(), i.hpgPaymentId(), i.billingValue(),
                i.hpgValue(), i.fixed(), i.note());
    }

    public List<Run> runs(int limit) {
        return jdbc.query("SELECT * FROM recon_runs ORDER BY started_at DESC LIMIT ?", (rs, n) -> run(rs), limit);
    }

    public Optional<Run> run(UUID id) {
        return jdbc.query("SELECT * FROM recon_runs WHERE id = ?", (rs, n) -> run(rs), id).stream().findFirst();
    }

    public List<Item> items(UUID runId) {
        return jdbc.query("SELECT * FROM recon_items WHERE run_id = ? ORDER BY fixed, kind, id", (rs, n) -> new Item(
                rs.getString("kind"), rs.getString("bill_no"), rs.getObject("hpg_payment_id", UUID.class),
                rs.getString("billing_value"), rs.getString("hpg_value"), rs.getBoolean("fixed"), rs.getString("note")),
                runId);
    }

    private static Run run(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp f = rs.getTimestamp("finished_at");
        return new Run(rs.getObject("id", UUID.class), rs.getString("trigger"), rs.getTimestamp("from_ts").toInstant(),
                rs.getTimestamp("to_ts").toInstant(), rs.getTimestamp("started_at").toInstant(),
                f == null ? null : f.toInstant(), rs.getInt("checked"), rs.getInt("matched"), rs.getInt("fixed"),
                rs.getInt("open_issues"), rs.getString("error"));
    }

    private static Timestamp ts(Instant i) {
        return Timestamp.from(i);
    }
}

package io.github.yuvrajtiwary.earlybird.persistence;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Outbound bytes per UTC month (issue #243): Render's free plan includes 5 GB a month and stops the service once
 * they're used. Kept in Postgres so the total survives restarts and deploys.
 */
@Repository
public class EgressRepository {

    /**
     * @param month         first day of the UTC month
     * @param sentBytes     what the month has used so far
     * @param checkBudgetKb the board-check budget last stored, in estimated KB an hour, or null
     */
    public record Month(LocalDate month, long sentBytes, Double checkBudgetKb) {}

    private final JdbcClient jdbc;

    public EgressRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Adds {@code addedBytes} to the month (creating its row) and stores {@code checkBudgetKb} unless it's null, in
     * one statement.
     *
     * @return the month after the addition
     */
    public Month add(LocalDate month, long addedBytes, Double checkBudgetKb, Instant now) {
        return jdbc.sql("""
                        insert into egress_months (month, sent_bytes, check_budget_kb, updated_at)
                        values (cast(:month as date), :added, cast(:budget as double precision), :now)
                        on conflict (month) do update set
                            sent_bytes = egress_months.sent_bytes + excluded.sent_bytes,
                            check_budget_kb = coalesce(excluded.check_budget_kb, egress_months.check_budget_kb),
                            updated_at = excluded.updated_at
                        returning month, sent_bytes, check_budget_kb
                        """)
                .param("month", month.withDayOfMonth(1))
                .param("added", Math.max(0, addedBytes))
                .param("budget", checkBudgetKb)
                .param("now", Sql.ts(now))
                .query((rs, row) -> new Month(rs.getObject("month", LocalDate.class), rs.getLong("sent_bytes"),
                        rs.getObject("check_budget_kb", Double.class)))
                .single();
    }

    /** The check budget stored last, this month or an earlier one. */
    public Optional<Double> lastCheckBudgetKb() {
        return jdbc.sql("""
                        select check_budget_kb from egress_months where check_budget_kb is not null
                        order by month desc limit 1
                        """)
                .query(Double.class)
                .optional();
    }
}

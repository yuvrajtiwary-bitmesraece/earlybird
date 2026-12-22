-- Issue #243: Render's free plan includes 5 GB of outbound traffic a month, and stops the service for the rest of the
-- month once it's used. The poller adds what the container sent (its own /proc/net/dev counter) to the month's row at
-- every planning round, so the total survives restarts, and plans its board checks to fit what the month has left.
create table egress_months (
    month           date             primary key check (extract(day from month) = 1), -- first day of the UTC month
    sent_bytes      bigint           not null default 0 check (sent_bytes >= 0),
    -- the board-check budget the governor last settled on, in estimated KB an hour, so a restart resumes it
    check_budget_kb double precision,
    updated_at      timestamptz      not null default now()
);

-- December 2026 began before this counter. Render's billing page read 4.52 GB at 14:27 UTC on 2026-12-22, with data up
-- to about 13:00 UTC (its usage lags ~1.5 h), and the service was sending ~6.2 MB an hour. So the month's usage at the
-- moment this runs is estimated from that reading, rounded up. Production only; nothing is seeded after December.
insert into egress_months (month, sent_bytes)
select date '2026-12-01',
       4525000000 + ceil(6200000 * extract(epoch from (now() - timestamptz '2026-12-22 13:00:00+00')) / 3600)::bigint
where now() < timestamptz '2027-01-01 00:00:00+00'
  and current_schema() = 'earlybird';

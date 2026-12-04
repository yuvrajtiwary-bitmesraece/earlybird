-- Issue #193: a board that stopped being checked (removed by the company, a run of 404s, or 20 failures in a row) kept
-- its jobs open for good, so they stayed on /live and in /jobs and their queued alerts could still go out. From now on
-- a board's jobs close when it stops; this closes those of the boards stopped already (129 jobs on 3 boards on
-- 2026-12-04) and cancels their queued alerts, as the closed event does. A board that answers again reopens the jobs
-- it still lists on its next check.
with closed as (
    update postings p set closed_at = now()
    from boards b
    where b.id = p.board_id and not b.enabled and p.closed_at is null
    returning p.id
)
update alerts a set status = 'cancelled'
from closed c
where a.posting_id = c.id and a.status = 'queued';

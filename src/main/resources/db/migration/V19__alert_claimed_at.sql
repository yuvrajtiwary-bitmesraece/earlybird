-- Issue #203: when the notifier claimed an alert ('queued' -> 'sending'). An instant alert still 'sending' long after
-- its claim belongs to a process that died mid-send; the outbox relay puts it back to 'queued' so it is sent after
-- all. Rows claimed before this column existed keep null and are left alone.
alter table alerts add column claimed_at timestamptz;

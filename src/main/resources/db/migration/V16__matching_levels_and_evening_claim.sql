-- Issue #188.

-- One evening message a day: the digest call may arrive twice (QStash delivers at least once), and a second run
-- sent everyone the quiet-day note again. The day (IST) of the last digest or note sent to each user.
alter table users add column last_evening_on date;

-- V14 turned staff+ product, program and project manager postings into "unknown" unless a staff-level word was in
-- the title, but missed "Senior", "Sr" and "Lead". Those are senior, as the keyword tagger says, and unknown reached
-- freshers when no years were stated.
update posting_tags t set seniority = 'senior'
from postings p
where p.id = t.posting_id and p.closed_at is null
  and t.role_category in ('product_management', 'data_analysis') and t.seniority = 'unknown'
  and p.title ~* '(^|[^a-z0-9])(senior|sr|lead)([^a-z0-9]|$)'
  and p.title ~* '(^|[^a-z0-9])(product manager|product owner|program manager|programme manager|project manager|assistant manager|asst.? manager|deputy manager)([^a-z0-9]|$)';

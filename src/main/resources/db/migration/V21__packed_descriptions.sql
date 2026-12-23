-- Issue #253: a queued posting's description is stored deflated, with a format byte in front (PackedText). The
-- text was ~300 KB an hour of what the service sends the database, against Render's 5 GB a month. description_text
-- stays for rows an older instance writes during a deploy; both columns are read and cleared.
alter table postings add column description_z bytea;

-- The tagging queue and the outbox relay look only at postings that still hold a description (V4, V5).
create index postings_untagged_z_idx on postings (first_seen_at) where description_z is not null;
create index postings_unpublished_z_idx on postings (first_seen_at)
    where event_published_at is null and description_z is not null;

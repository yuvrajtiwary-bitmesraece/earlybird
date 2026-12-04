-- Issue #195: Zoho Recruit careers sites, where many Indian IT and product companies hire, as an eighth job source.
alter table boards drop constraint boards_source_check;
alter table boards add constraint boards_source_check
    check (source in ('greenhouse', 'lever', 'ashby', 'keka', 'workday', 'eightfold', 'oracle', 'zoho'));
alter table postings drop constraint postings_source_check;
alter table postings add constraint postings_source_check
    check (source in ('greenhouse', 'lever', 'ashby', 'keka', 'workday', 'eightfold', 'oracle', 'zoho'));

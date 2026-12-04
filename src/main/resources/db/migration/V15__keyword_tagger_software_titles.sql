-- Issue #186: the keyword tagger tagged "SDE1", "SDE-2", "SDET1", "Software Engineering", "SW Development Engineer",
-- "Software Engr", "Developers", MLOps, Kubernetes, cloud operations and architecture, identity and access
-- management and "Forward Deployed Engineer" titles "other", so they reached nobody. Open postings it tagged that
-- way are re-tagged with its new title rules, in its rule order (each update only takes what is still "other"), so
-- they show on /live and in /jobs straight away. Gemini's own "other" stays: it read the whole posting.

update posting_tags t set role_category = 'security'
from postings p
where p.id = t.posting_id and t.tagger = 'fallback' and t.role_category = 'other' and p.closed_at is null
  and p.title ~* '(^|[^a-z0-9])(identity (&|and) access|iam engineer)([^a-z0-9]|$)';

update posting_tags t set role_category = 'devops_sre_cloud'
from postings p
where p.id = t.posting_id and t.tagger = 'fallback' and t.role_category = 'other' and p.closed_at is null
  and p.title ~* '(^|[^a-z0-9])(mlops|ml ops|kubernetes|cloud operations|cloud architect|cloud architecture)([^a-z0-9]|$)';

update posting_tags t set role_category = 'data_engineering'
from postings p
where p.id = t.posting_id and t.tagger = 'fallback' and t.role_category = 'other' and p.closed_at is null
  and p.title ~* '(^|[^a-z0-9])data engg([^a-z0-9]|$)';

update posting_tags t set role_category = 'qa_test'
from postings p
where p.id = t.posting_id and t.tagger = 'fallback' and t.role_category = 'other' and p.closed_at is null
  and p.title ~* '(^|[^a-z0-9])sdet([- ]?([1-4]|i{1,3}|iv))?([^a-z0-9]|$)';

update posting_tags t set role_category = 'backend'
from postings p
where p.id = t.posting_id and t.tagger = 'fallback' and t.role_category = 'other' and p.closed_at is null
  and p.title ~* '(^|[^a-z0-9])(software engineering|software engr|software engg|software development|(sw|software) development engineer|sw engineer|(sde|mts)([- ]?([1-4]|i{1,3}|iv))?|member of technical staff|developers|forward deployed engineer)([^a-z0-9]|$)';

-- "Trainee" made a job an internship; in India a "Graduate Engineer Trainee" is a full-time fresher job.
update posting_tags t set seniority = 'new_grad', employment_type = 'unknown'
from postings p
where p.id = t.posting_id and t.tagger = 'fallback' and p.closed_at is null
  and t.seniority = 'intern' and t.employment_type = 'internship'
  and p.title ~* '(^|[^a-z0-9])trainees?([^a-z0-9]|$)'
  and not p.title ~* '(^|[^a-z0-9])(intern|internship|apprentice)([^a-z0-9]|$)';

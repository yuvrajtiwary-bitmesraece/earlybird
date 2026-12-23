# Changelog

All notable changes to EarlyBird are listed here. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and the project uses [Semantic Versioning](https://semver.org/):

- **Major:** a change that breaks existing users or operators, for example a configuration variable that has to be
  renamed.
- **Minor:** a new feature.
- **Patch:** a fix.

The version lives in `pom.xml` (`<revision>`). When a new version reaches production, the deploy workflow publishes
it as a [GitHub Release](https://github.com/yuvrajtiwary-bitmesraece/earlybird/releases) with this file's section
for it. See [CONTRIBUTING.md](CONTRIBUTING.md#versions-and-the-changelog).

## [Unreleased]

### Added
- Zoho Recruit, an eighth source, and 26 Indian IT and product companies that hire through it: NPCI, Yubi,
  Wissen, Algoleap, iLink Digital, Indium, Quadeye, nCircle Tech, SRM Technologies and more, with about 430 open
  India tech jobs. One request reads a whole board, and a board is checked at most every 15 minutes
  ([#195](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/195)).
- Experience choices of 3–5, 5–8 and 8+ years, so experienced SDEs, analysts and product and engineering managers
  get the senior, lead, staff and manager jobs their years fit. The bot stopped at 2–3 years, and senior and staff+
  jobs reached nobody, engineering-manager jobs included. A job whose stated maximum is well below your years (a
  "0–2 years" job for someone with 6) no longer reaches you. Nothing changes for 0–3 years, except that mid-level
  jobs with no years stated now reach people with 1–3 years ([#188](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/188)).
- 11 more companies found by December's board discovery, among them AlphaSense, AlphaGrep Securities, Celigo,
  MoonPay, Mistral, Backblaze and TranZact ([#179](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/179)).
- 19 more companies from the scheduled December discovery run, among them Inc42, Ketto, disprz, amber, Procol,
  Snitch and The Whole Truth Foods ([#181](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/181)).
- Product and program managers, data and business analysts, and engineering managers are job families you can
  pick, so their jobs reach you: Associate Product Manager, Product Analyst, Business Analyst, Program Manager,
  Engineering Manager and the like. About 580 open jobs of these kinds were already in the feed, unseen
  ([#174](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/174)).
- `/live` shows 100 jobs a page, with links to older pages (about a day of India jobs), instead of only the 50 newest
  ([#169](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/169)).
- agilon health's careers site, whose two India jobs are Associate Software Engineer roles in Gurgaon and Bangalore
  ([#165](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/165)).
- The Telegram `/admin` summary shows resident memory and process uptime when available
  ([#74](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/74)).
- 213 more MNCs and their India tech centres, from their own careers sites: UKG, Blackstone, Cloudflare, Genpact,
  UPS, GE Vernova, Hitachi, LSEG, PwC, NTT DATA, Nike, Red Hat and 201 more, about 14,890 open India jobs
  ([#149](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/149)).
- Oracle Recruiting Cloud is a seventh job source, so EarlyBird now reads 22 more employers' own careers sites:
  Oracle, Honeywell, American Express, Texas Instruments, Nokia, BNY, Emerson, Cummins, Zensar and more, about
  2,390 open India jobs on 2026-12-02 ([#150](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/150)).
- 12 more employers that post SDE 1 and fresher roles in India: Qualcomm, Vodafone, Lam Research and Ericsson,
  whose careers sites run on Eightfold like Microsoft's (about 1,040 open India jobs between them), and the Indian
  startups Chalo, Truemeds, Kuku FM, Teachmint, WorkIndia, Gameberry Labs, Niyo and Adda247 on Keka
  ([#135](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/135)).
- The website has its own icon: the pink sun with the bird crossing it, in the browser tab and on a phone's home
  screen. Before, the tab showed Netlify's logo on earlybirdjobs.netlify.app and a blank page elsewhere
  ([#60](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/60)).
- Microsoft's India jobs: its careers site runs on Eightfold, which is now a sixth job source. Microsoft had 189
  open India jobs on 2026-12-02 and posts about a dozen a day, many of them SDE roles. Like Workday, a regular check
  reads only the newest jobs and one full list a day notices closed ones
  ([#118](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/118)).
- Workday is a fifth job source, and 150 MNCs and their India tech centres that post there are watched: NVIDIA,
  Walmart, Salesforce, Cisco, Intel, Visa, Mastercard, PayPal, Adobe, Wells Fargo, Morgan Stanley and more, with
  over 10,000 open India jobs between them. MNCs post most SDE1 and fresher roles in India, and the startup platforms
  had few. Only India jobs are read, a regular check reads just the newest page, and one full list a day notices
  closed jobs, so the hourly check budget holds
  ([#110](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/110)).
- Links to the website show a preview card, with the page's title, a description and the welcome image, when
  shared on WhatsApp, LinkedIn, X or Telegram ([#59](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/59)).
- The home page, the footer and the README link to [Fledgling](https://github.com/yuvrajtiwary-bitmesraece/fledgling),
  EarlyBird's sibling for practicing the interview ([#77](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/77)).
- `/status` shows the running version and links the short commit hash to GitHub when build metadata is available
  ([#26](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/26)).
- `robots.txt` asks crawlers to skip the API, monitoring and webhook routes
  ([#61](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/61)).
- The website works better with a keyboard and a screen reader: a "Skip to content" link, a labelled menu that
  marks the current page, a clearer focus outline, and the logo hidden from screen readers
  ([#62](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/62)).
- On a day with nothing for the evening digest, the bot sends a short note at 20:00 instead: how many new postings
  it checked and how many alerts reached you, so a quiet day doesn't look like a stopped bot
  ([#89](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/89)).
- The website is also at <https://earlybirdjobs.netlify.app>, a shorter address for sharing, which Netlify
  proxies to the app on Render ([#91](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/91)).
- The live feed can be filtered by role, place (India or remote), level (fresher-friendly or internships) and a
  search, and each job shows its company's logo, or an icon for its kind of work
  ([#94](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/94)).
- The website weaves in Fledgling, EarlyBird's sibling for mock interviews: a menu link, a step and a section on the
  home page, and a line on the live feed. It also has a "Browse live jobs" button under "Open in Telegram", and a
  "Back to home" link on every inner page ([#93](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/93)).
- Every alert has a **Mock interview ↗** button that opens Fledgling, EarlyBird's sibling, to practice an interview
  for that role. The bot mentions Fledgling once when alerts go on and at the end of /help
  ([#96](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/96)).
- Every job on the home page and the live feed has a **Practice** link: a free Fledgling mock interview for that
  exact job, with its title, company and skills filled in. The live feed also filters by seniority (junior,
  mid-level, senior, staff and above) ([#98](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/98)).
- Each match in `/jobs` has a **Mock interview ↗** link too, like the alert button
  ([#102](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/102)).
- 140 more companies that post software, data and AI/ML roles in India or remotely, with 3,283 open India or
  remote jobs between them when added. That's 482 seed companies, and over 760 boards with discovery's
  ([#100](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/100)).

### Changed
- EarlyBird keeps itself inside Render's 5 GB a month of outbound traffic instead of running out: Render suspends
  the service for the rest of the month once the 5 GB are used, which stops alerts, the website and the bot. The
  app counts the bytes it really sends (the container's own counter), keeps the month's total in the database
  across restarts, and gives the board checks what the rest of the month allows, a little under the allowance.
  Boards are checked by how many wanted jobs they post for the bytes a check costs: a Greenhouse, Lever or Ashby
  check costs a fraction of a kilobyte, a Keka, Workday or Zoho check several, so the same freshness needs under
  half the bytes. When the month is short, quiet boards slow down first; only if even every board every 6 hours
  doesn't fit do all of them slow, at worst to once a day, and the nightly catch-up takes fewer jobs (none in the
  last 1%). `/status` shows the month's use, the rate now and allowed, and how long a wanted job waits.
  `EGRESS_MONTHLY_MB` (default 5000; 0 turns this off) is the allowance. December 2026 starts from the 4.52 GB
  Render showed that day, so its last nine days run slower; January starts fresh
  ([#243](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/243)).
- A changed job list sends its job ids to the database once instead of three times, and only the ids the board's
  last list didn't have are looked up: about half a megabyte an hour less outbound traffic. Idle Kafka
  consumers ask the brokers about 65% less often (50-second long polls, a heartbeat a minute, metadata every 15
  minutes) ([#243](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/243)).
- The bandwidth limit counts what Render bills, so the board checks get the bandwidth the month really has left.
  It counted every byte the container sent, about 1.8 times Render's figure: the IP and TCP headers of ~12,000
  packets an hour (many of them acknowledgements that carry no data) and Render's own ~840 health checks an hour,
  which never reach the internet. Both now come off the count, and it stays at or a little above Render's. The Kafka
  monitor asks the cluster once a minute with one request instead of two every 30 seconds, and idle Kafka consumers
  wait 2 minutes for events instead of 50 seconds ([#245](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/245)).
- Starting the app no longer rewrites all ~1,210 seed boards: it reads the stored boards first and writes only new
  boards and changed domains, about 0.35 MB less outbound traffic on every deploy or restart. The bytes the app
  writes to its sockets are counted by destination (`earlybird_network_socket_sent_bytes_total{peer}`: database,
  Kafka, Redis, each job platform, Gemini, Telegram, answers to requests), from the JVM's flight recorder, to find
  the ~0.5 MB an hour that Render bills but no known part explains
  ([#247](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/247)).
- The bandwidth limit stops counting about 0.2 MB for every metrics scrape. `/actuator/prometheus` left the container
  as ~220 KB of plain text that Render's edge compressed to the ~13 KB Render bills; plain text and JavaScript are
  now gzipped by the app. That was the whole gap between the limit's count and Render's bill (1.88 against 1.45 MB
  in an hour with two scrapes), so board checks were held back for nothing. The database, the largest real part at
  ~0.8–1.0 MB an hour, keeps its five connections open for 2 hours and prepares each statement on first use: it
  opened ~25 connections an hour, and nearly every statement sent its SQL text again. Kafka's brokers, which Aiven
  hands out as IP addresses, count as Kafka in the socket counts
  ([#249](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/249)).
- New-job events leave the job description in the database: the enricher, their only reader, takes it from there.
  The text was most of each event, about 40 KB an hour to Kafka that nothing read
  ([#251](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/251)).
- Descriptions waiting to be tagged are stored deflated (`postings.description_z`, migration V21): ~5.7 KB of text
  per new job packs to ~45% of that, about 170 KB an hour less to the database. A board's first check after a
  restart reads its open jobs from the database and looks up only the other listed ids, instead of sending the
  whole list (~1.3 MB over the day after every deploy, with boards on daily checks)
  ([#253](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/253)).
- A compared list sends the database only what changed: the jobs that left it and the stored ones that came back,
  instead of every listed id. That works whenever the board's open jobs are known exactly (just read after a
  restart, or the last list was the whole list with nothing counting misses); otherwise the whole list goes as
  before. In the first hour after #253 the database was 858 KB of ~165 checks, ~2.9 KB a check against a board
  request of 0.2–0.8 KB, and the listed ids were most of it
  ([#255](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/255)).
- Every call to a job board is counted by platform and outcome (`earlybird_source_calls_total`), with the bytes
  each platform sends back (`earlybird_source_body_bytes_total`), so the traffic each platform costs can be read
  off `/actuator/prometheus`. A board with no openings that's still empty skips the database compare, as an
  unchanged list does. `POLLER_MAX_INTERVAL_MINUTES` (default 45) sets the longest a board waits between checks:
  at 45 minutes ~1,200 boards cost at least ~1,600 checks an hour, so a lower `POLLER_CHECKS_PER_HOUR` only takes
  effect with a longer wait ([#233](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/233)).
- EarlyBird sends far less over the network, so it stays inside Render's free 5 GB a month. It had used 4.47 GB by
  22 December and would have been suspended around the 25th. It still checks every company as often and keeps
  every job. What changed: a list that hasn't changed since the last check only updates the board's times, instead
  of being compared with the database again, which was most checks. Those times are written once per round, not
  once per board. A pooled database connection is re-checked only after 30 s idle. Idle Kafka consumers ask
  for new events every 20 s instead of every 5 s, and an event still arrives at once
  ([#222](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/222)).
- `/live` refreshes every 3 minutes, as often as boards are checked, instead of every minute, and stops after 30
  minutes nobody uses it. One tab left open all day used half the site's daily byte budget, and two used all of
  it, after which every visitor got 503 until midnight UTC. The matcher no longer loads every user in a job family
  for a posting whose place none of them could fit ([#234](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/234)).
- EarlyBird reads about 3 GB a month less from its database, out of Supabase's free 5 GB: each check round
  counts failing boards instead of loading them all, re-plans check intervals every 9 minutes instead of every 3,
  and stops rewriting jobs that haven't changed
  ([#176](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/176)).
- Discovered company names drop trailing legal forms and all-caps names are title-cased while short acronyms are
  preserved ([#37](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/37)).
- With over 1,150 boards, quiet ones may be checked every 45 minutes instead of 30 so the hourly check budget
  holds, and a tick stops starting new board checks after 150 seconds, leaving the rest for the next tick
  ([#149](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/149)).
- Every job on the website shows its company: a job whose company has no logo shows the company's name in the
  same white tile, instead of a role icon ([#147](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/147)).
- Fledgling links on the website open in a new tab, so EarlyBird keeps your place in the job list and its filters
  ([#133](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/133)).
- Gemini tags a tick's new jobs in one call instead of two or three: the tagger waits up to 45 seconds for the
  rest of the tick, so alerts can take up to about half a minute longer. It also leaves the day's last 20
  Gemini calls for reading new users' resumes
  ([#129](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/129)).
- The home page says up front what EarlyBird is: every job comes from the company's own careers page, so it's
  real and the link opens the company's application, never a repost, and it's free with no ads
  ([#127](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/127)).
- Gemini's daily calls go only to jobs that could reach someone: in India or remote, a tech role, and not senior.
  About 9 in 10 new postings are none of those and get keyword tags instead, and a call now carries up to 15 jobs.
  The nightly catch-up uses Gemini only while more than 100 of the day's calls are left, so new jobs keep theirs.
  On 2026-12-01 the budget ran out by 03:30 IST ([#116](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/116)).
- Boards that post fresher, junior and intern tech jobs are checked first, and only tech jobs make a board busy,
  so the same hourly check budget goes to the jobs users want. Quiet boards are checked more often too, every 21
  minutes instead of 27 ([#100](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/100)).
- The website has the bot's look: a navy night warming to an alpenglow dawn, with the logo drawn from the Telegram
  cards. The home page now shows an example alert, the newest tech jobs in India, how it works and what's under the
  hood. The site is dark only, and still uses no images, scripts or external fonts
  ([#87](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/87),
  [#58](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/58)).
- The home page lists the newest tech jobs from everywhere, and its copy no longer says India only, because the feed
  covers India, remote and abroad ([#93](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/93)).
- A calmer, cleaner home page, in the spirit of Fledgling's: a centred headline, an **Explore Fledgling** button under
  **Browse live jobs**, the example alert with Stripe's real logo card floating gently, a feature grid and a closing
  call to action. The menu has plain links (no Open in Telegram button) and scrolls away with the page, and the pink
  words in headings use the same font and size as the rest. The "watching N job boards" pill is gone
  ([#98](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/98),
  [#106](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/106)).
- The README, the spec and the interview notes say what exists today: about 1,200 companies, quiet boards checked
  every 9 to 45 minutes, keyword rules next to Gemini, and Kubernetes, Helm and Terraform as planned, not built
  ([#217](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/217)).

### Fixed
- Open jobs on big Workday sites are no longer closed by mistake. A full list that a 429 cut short went on, at
  a later check, from where it stopped with the total read when it was cut, so jobs posted or closed in between
  left the oldest out of a list called complete, and two such days closed them. A resumed list now reads the
  first page again for today's total and goes on from one page back; if more than a page moved, that day's
  list closes nothing. The nightly catch-up no longer lists Workday, Oracle and Eightfold boards in full (up to
  50 pages each) just to find job links it already had, which drew Workday 429s and lost a cut list's place
  ([#241](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/241)).
- A Workday or Oracle site with no India jobs is asked again at every check instead of answered from memory. One
  odd answer, replayed three times, passed the guard on a sudden empty list and could close every job a board had.
  A site's first India job is now seen at the next check instead of up to a day later ([#233](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/233)).
- Greenhouse jobs past the 5 detail calls a check makes are left for the next check instead of stored without a
  description, where they were never tagged and never reached anyone ([#233](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/233)).
- Workday's stalest boards are checked first. Workday checks one board at a time, and boards waited for their turn
  in random order, so the stalest waited hours (p90 5 hours, worst 32) while others were checked every few minutes
  ([#230](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/230)).
- Oracle Recruiting Cloud jobs that go live dated days back (Oracle, Honeywell, Emerson, Nokia and others) are
  found within 6 hours instead of up to a day later. They sort below the newest page, so only a full India list
  finds them, and that list is now read every 6 hours instead of once a day
  ([#224](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/224)).
- A small crafted resume PDF can no longer crash the bot. PDFBox keeps an object for every character it reads, and
  the 15,000-character cap only trimmed the finished text, so a few KB of PDF that draw 500,000 characters ran the
  heap out and the app restarted. Reading now stops at 60,000 characters (about 30 MB at most), and when the 20 s
  limit gives up on it ([#231](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/231)).
- Big Workday sites (Hitachi, JLL, Micron, Amgen, PTC, Wells Fargo, Northern Trust and others) no longer get
  stuck. A full list or a batch of new jobs that Workday cut short with a 429 used to be thrown away and started
  again at the next check, for days, so those sites' new jobs never arrived and the boards headed for being turned
  off. The pages and descriptions already read are now kept and the next check goes on from there. Workday calls
  also slow down after a 429 and speed up again as Workday keeps answering, a tick checks one Workday board at a
  time, and 429s alone no longer turn a board off (which closed all its jobs) ([#226](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/226)).
- The bot's logs no longer carry a Telegram user id, which is also the person's chat id: a user who blocks the bot
  is logged by our own id, and a failed update by its update id and the error's class. `/admin_tick` takes the tick
  lock the way scheduled ticks do, so a deploy can't leave it held. `/stats` counts only the alerts you were sent,
  not skipped or cancelled ones. A forged score or daily-cap button is refused instead of saved
  ([#237](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/237)).
- A deploy or crash in the middle of a tick no longer stops every board check for 10 minutes. The cut-short
  tick's lock is now given back as soon as shutdown starts, even right after a Redis blip, and the tick's lock
  lasts 3 minutes and is renewed while the tick runs, so a process that dies without giving it back blocks
  ticks for 3 minutes at most ([#228](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/228)).
- `--validate-boards` no longer counts the word "in" or Indiana's "IN" as India, and counts every city EarlyBird
  knows, as production does ([#171](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/171)).
- A job list whose connection breaks while it is being read is retried as a network error, instead of failing
  that board's check at once as "unreadable JSON"
  ([#213](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/213)).
- Your name no longer reaches Gemini with your resume when it sits under a "RESUME" or "CURRICULUM VITAE" heading,
  shares a line with your email or phone, or appears in a "Name:" line or the closing declaration. "Personal
  details" lines (father's name, date of birth, gender, marital status, religion, caste, nationality) are left out
  too ([#199](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/199)).
- A job a company takes down closes on the next check, as it should, instead of staying in /live and /jobs until
  something else on the board changes. A board that empties closes its jobs too; they used to stay open for good
  ([#201](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/201)).
- Zoho Recruit jobs that give no description, experience or job type are tagged from their title and reach
  matching users, instead of being stored and never announced
  ([#201](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/201)).
- Instant alerts aren't lost any more when Telegram or the network is down for a few seconds, or when the app
  restarts mid-send: they are sent on a later tick instead of being marked failed or left "sending" for good. An
  alert that wasn't sent no longer counts against your daily limit, and an alert moved to the evening digest
  because you were over the limit can't arrive instantly as well
  ([#203](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/203)).
- Jobs asking for "up to 2 years" (or "less than 2 years", "max 2 years", "2 years or less") reach freshers. They
  were read as "2 years or more", so freshers never got them and people with a year got them at a lower score
  ([#205](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/205)).
- Operations hardening ([#207](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/207)):
  - The request-body limit runs before anything reads the body, so an oversized PUT, PATCH or DELETE form body
    is refused instead of read whole.
  - Job locks are given back while Redis is still up at shutdown. Before, they were held until their lease ran
    out, and the next process waited for it.
  - A failed /admin_tick, or a Redis lock call whose reply timed out, no longer keeps the tick lock for its full
    lease.
  - Each nightly maintenance step runs even if an earlier one fails.
  - A board whose check crashes is reported as that board's error by the validator, and the run goes on.
- A database outage of more than about half a minute no longer loses events. Each event that failed meanwhile
  went to the dead-letter topic after 36 s of retries, and a new job's event going there meant nobody got its
  alert. A failure caused by the database being away now keeps retrying every 30 s for up to 30 minutes
  ([#209](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/209)).
- New Greenhouse jobs that the board's full-content list didn't have yet are described with a call of their own
  (at most 5 per check). They were stored without a description, so they weren't announced or matched until the
  nightly catch-up, and not at all outside India
  ([#211](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/211)).
- Jobs of a board that stopped being checked (removed by the company, or failing for a day) close, so they leave
  /live and /jobs and their queued alerts are cancelled. They stayed open for good: 129 jobs on 3 boards on
  2026-12-04. If the board answers again, the jobs it still lists reopen
  ([#193](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/193)).
- A search on /live with a control character in it, such as `?q=%00`, no longer fails with a server error
  ([#193](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/193)).
- A mistyped address or a server error shows a page in EarlyBird's look with a way back, instead of Spring's
  "Whitelabel Error Page" ([#193](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/193)).
- New-posting counts on /stats, the home page and the quiet-day note leave out reposts, as /live does
  ([#193](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/193)).
- With the database nearly full, closed jobs are kept 30 days instead of 14, the repost window, so a job closed and
  posted again within it is still found as a repost ([#193](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/193)).
- A job open for over a month, closed and posted again under a new id, is a repost again and isn't alerted as new
  ([#190](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/190)).
- A board switched back on after failing for days no longer sends every job posted while it was off as found
  minutes ago: its next check is a first check, and only jobs published in the last 48 hours go out
  ([#190](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/190)).
- A board whose check crashes backs off and stops like any failing board, instead of crashing again on every tick.
  A NUL character in a job, which the database refuses, no longer crashes it
  ([#190](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/190)).
- The time from publishing to alert on /stats leaves out Workday, which dates its jobs only to the day
  ([#190](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/190)).
- `/start` no longer says "Alerts are on" while your alerts are paused: it says they're paused and that /unpause
  turns them back on ([#183](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/183)).
- Changing your preferences or sending a resume while alerts are paused no longer loses the open jobs that already
  match you. They were skipped then, and never offered again after /unpause
  ([#183](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/183)).
- A button on an old setup message, such as "2–3 years", no longer changes your saved experience or internships
  days later. An experience or internships picker from /prefs sent before this fix says it's out of date; open
  /prefs again ([#183](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/183)).
- A resume the bot couldn't read (a scanned, password-protected, broken or very slow PDF) no longer counts towards
  your three new resumes a day, and neither does one turned away because everyone's daily limit was reached
  ([#183](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/183)).
- A resume that fails to read for an unexpected reason gets a reply asking you to send it again, instead of
  "Reading your resume…" staying on screen with no answer
  ([#183](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/183)).
- `/skills add Kafka` and other commands work when the words after the command start on the next line or after a
  no-break space ([#183](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/183)).
- The evening digest can't arrive twice: a second delivery of the 20:00 call (QStash delivers at least once) sent
  everyone the quiet-day note again, even people who had just got their digest
  ([#188](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/188)).
- With Redis away, the daily alert cap let one alert fewer through than you chose
  ([#188](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/188)).
- A profile without skills (the resume step skipped) scored 0 on every job's skills, so only perfect matches on
  everything else reached it. Skills now count as half a match until you add some
  ([#188](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/188)).
- A rejected Gemini call (a bad key or a retired model) pauses Gemini as repeated failures do, so a
  misconfiguration can't spend the day's calls ([#188](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/188)).
- Senior product, program and project manager jobs were tagged with no level, which let them reach freshers when
  no years were stated. They are senior again ([#188](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/188)).
- More software jobs reach you: titles like SDE1, SDE-2, SDET1, MTS1, Software Development Engineer, Software
  Engineering, MLOps and Kubernetes roles were filed as "other" when Gemini didn't tag them. Open ones were re-tagged.
  The keyword tagger also stopped reading a company's age, a degree or a bond as required experience, a "contract
  tests" mention as a contract job, and a trainee role as an internship. Remote jobs in Europe, the Americas or
  countries without India no longer reach "Remote (India)", and Lever's jobs in India are recognised as India
  ([#186](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/186)).
- The operator-only metrics page can't be reached without its token through an encoded address any more, and a
  first visit to /live no longer loses logo tiles to the per-address limit. Netlify can now keep the tiles, cards
  and pictures on its edge ([#184](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/184)).
- Monthly board discovery no longer fails after finding companies: it cuts their list tiles as well as their logo
  cards ([#179](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/179)).
- When Workday's pause after a 429 ends, the boards it held back come back over five ticks instead of all in the
  same second, which had set off the next 429 straight away. A company added on its own, like agilon health, gets
  its first Workday check before the boards of a big batch added earlier
  ([#167](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/167)).
- A tick starts its new boards' first checks before its regular checks, so a new Workday board's first check is
  no longer always caught by a pause its tick's own checks set off
  ([#172](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/172)).
- Jobs whose place is written like "India_Gurgaon", as some Workday sites do, now get their city, so they reach
  users who chose that city ([#165](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/165)).
- Workday's daily full lists no longer all come due at midnight IST, a burst that Workday, which rate-limits
  EarlyBird's server, answered with 429s: each board's comes at its own time of day. A tick takes on at most one
  new Workday board, so the 198 added in #149 phase in without crowding out the boards already watched
  ([#155](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/155)).
- CI and deploys no longer go red when Maven Central rate-limits GitHub's runners: the jar is built once with
  Maven's cache and the Docker image only packages it, and logging in to the image registry is retried
  ([#153](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/153)).
- Greenhouse jobs whose location only says "In-Office" or "Hybrid" take their place from the board's posting
  location field, so Cloudflare's Bengaluru jobs count as India
  ([#149](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/149)).
- A job board that suddenly lists hundreds of "new" jobs (a site that changed its ids) is stored like a first
  check instead of describing and announcing each one, and the database is kept under the free plan's 500 MB
  ([#145](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/145)).
- The website can't be used to break the free tier or slow the job checks: it sends at most 40 MB a day,
  counted as Tomcat writes it, runs at most two database queries at once, and every endpoint refuses request
  bodies over 1 MB ([#143](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/143)).
- Guards against abuse of shared resources: the in-memory rate limiter forgets buckets once they're full again, so
  a flood of throwaway Telegram accounts can't grow memory forever; Redis stops at 15,000 commands a day and
  falls back until the next, within Upstash's free month; and a PDF stuck parsing is abandoned after 20 seconds
  instead of holding up everyone's resumes
  ([#141](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/141)).
- Alerts and the website now use the same experience text: a job asking for exactly 2 years shows as "2 yrs"
  instead of "2–2 yrs" in Telegram and "2+ yrs" on `/live`, and a maximum alone shows as "up to N yrs" in both
  ([#83](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/83)).
- A deploy or restart during a tick no longer stops job checks for 10 minutes: the app gives back its job locks
  when it shuts down, so the next instance checks boards at its next turn
  ([#137](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/137)).
- Gemini calls that can't succeed no longer use up the day's budget. After a call fails on every retry,
  Gemini is paused for a few minutes instead of being tried again each tick; when Google says its daily quota
  is gone, calls stop until it resets; and calls start at least 4 seconds apart. Each person can have 3 new
  resumes read a day, so no one can spend everyone's budget by sending PDF after PDF
  ([#131](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/131)).
- Workday stopped answering some checks (429 Too Many Requests) when many of its boards came due at once. Workday
  limits a client across all its sites, so EarlyBird now makes at most one call a second to Workday as a whole, and
  after a 429 pauses all of it: 2 minutes, doubling while 429s continue, at most 10. A board that comes due during
  the pause waits for it instead of counting a failed check, which used to put dozens of healthy boards into backoff
  ([#120](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/120),
  [#124](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/124)).
- The keyword tagger no longer counts a job located outside India ("Seattle, WA") as remote from India because its
  description says "remote" ([#116](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/116)).
- A company's job board that keeps failing no longer sends a Telegram message: board failures go to the log, and
  `/admin` lists them on request ([#114](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/114)).
- A new board's jobs from the last two days are tagged and matched straight away even when its list carries no
  descriptions, as on Workday, instead of waiting for the nightly catch-up
  ([#112](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/112)).
- Cursor and Sagent India removed their job boards, so EarlyBird stops checking them. The admin notice for a board
  that keeps failing now says plainly which company's board went quiet and that alerts carry on
  ([#108](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/108)).
- The board validation CSV quotes company names and messages containing commas, quotes or line breaks
  ([#70](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/70)).
- On phones, the right half of the home page's **Browse live jobs** button couldn't be tapped: the picture's glow
  lay over it. Decorative layers no longer take taps
  ([#98](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/98)).
- Seed and ignore lists saved as CSV from Excel, Google Sheets or LibreOffice now load: a leading byte-order mark
  is skipped, and quoted company names are unquoted
  ([#82](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/82)).
- Jobs in Indian cities the tagger already knew, such as Lucknow, Thane and Secunderabad (and Bombay, Madras and
  Calcutta), now count as India everywhere else too: nightly catch-up, hot boards, board discovery, the `/live`
  India filter, Workday's India filter and the choice of which new jobs get a Gemini call. They all use one list of
  names ([#33](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/33)).
- Telegram messages longer than 4,096 visible characters are now truncated without breaking HTML tags, entities or
  Unicode characters; any remaining open tags are closed in the correct order
  ([#84](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/84)).
- The evening digest no longer loses jobs. A message that fails for a reason that may pass (a Telegram 5xx, a
  network error, a 429) is tried twice more, after 2 and 10 seconds; it used to be dropped with that day's jobs. An
  error for one person no longer ends the run for everyone after them, and a run that starts later than the day
  before still sees every job since the last one ([#239](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/239)).

## [1.3.0] - 2026-11-30

### Added
- Limits that keep the free-tier service up as traffic grows ([#56](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/56)):
  - per-address and daily limits on the website, API and images;
  - year-long caching for versioned images;
  - resumes read one at a time;
  - at most `NEW_USERS_PER_HOUR` new users an hour.
- Crash visibility ([#54](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/54)):
  - the admin is told when the app restarted after dying without a clean shutdown;
  - `/actuator/prometheus`, behind `METRICS_TOKEN`, shows memory (including resident memory), garbage collection
    and uptime.
- The bot has a profile photo, a short description for its profile page and shared links, and a description in an
  empty chat, so it no longer looks blank before Start
  ([#41](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/41)).

### Changed
- A new look ([#47](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/47)):
  - a new logo: a bird crossing the sun as it rises behind snowy peaks, mirrored in a still lake;
  - navy, cloud grey and alpenglow pink instead of orange;
  - every card a dawn sky with its content on frosted glass, and the question or point as its title, so each card
    reads on its own;
  - setup texts no longer repeat their card's question.
- Setup happens in one message ([#45](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/45)):
  - `/start` sends a welcome card with a single "Set up my alerts" button;
  - each step then replaces the last in place, with its card and progress bar, the answers so far and « Back from step 2;
  - skipping the resume turns the message into "all set", which now says whether open jobs that already match are
    on their way;
  - "Reading your resume…" turns into the result.
- The welcome message says "hundreds of tech companies" instead of a count that had gone out of date.

### Fixed
- The process stays inside Render's 512 MB: the heap is capped at 40% of memory (was 60%), native buffers at 64 MB,
  and glibc uses at most 2 malloc arenas. Before, the heap could grow until Render killed the container without
  a word ([#63](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/63)).
- A deploy no longer fails when Maven Central rate-limits the image build: each Maven step in the Dockerfile tries
  again after 30, 60 and 120 seconds ([#49](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/49)).
- Ticks left `running` when the process died are marked `failed` after 10 minutes, so tick history and the
  failed-ticks alert see them ([#7](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/7)).
- Jobs asking for 2+ years no longer reach people with under a year
  ([#50](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/50)):
  - a requirement stated late in a long posting reaches the tagger, and is read from the text if the model misses
    it;
  - a stated minimum now decides even when a posting is also tagged fresher-friendly.
- Locations such as "Indianapolis, IN" and "Indiana, United States" no longer count as India, so nightly catch-up
  doesn't spend Gemini calls on them and they don't make a board's checks more frequent
  ([#24](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/24); thanks @Aadithya-kl).

## [1.2.0] - 2026-11-29

### Added
- Board discovery ([#28](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/28)):
  - `--discover-boards` finds companies with open tech jobs in India in the Common Crawl URL index and checks them against the platforms' public APIs;
  - a monthly workflow proposes them, with logo cards, in a pull request;
  - the app loads `discovered-boards.csv` next to the seed list.

### Changed
- A tick takes on at most 20 boards that were never checked, so hundreds of new boards spread over a few hours instead of flooding one tick.

## [1.1.0] - 2026-11-29

### Added
- Header cards above the bot's main screens: welcome, each setup step (with a progress bar), all set, skills,
  `/prefs`, `/jobs`, `/stats`, `/help` and the evening digest
  ([#20](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/20)).
- Versioned releases. Every production deploy is listed under GitHub's Deployments and checked against
  `/actuator/info`, which now shows the version and commit
  ([#22](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/22)).
- Contributor guide, code of conduct, security policy, issue and pull request templates, and Dependabot
  ([#22](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/22)).

### Changed
- An answered setup step and a skipped resume step shrink to one line, so cards don't stack up at the end of setup.

## [1.0.0] - 2026-11-29

The first production release, live since 27 November 2026 on Render.

### Added
- **Job sources:** Greenhouse, Lever, Ashby and Keka. 342 companies that hire in India, checked with ETags where the
  platform supports them, with a baseline rule so jobs already open on a board's first check aren't announced as new.
- **Tagging:** Gemini reads each new job's role, seniority, experience, location, work mode and skills, 15 jobs per
  call within a daily budget. A keyword tagger takes over when Gemini is unavailable.
- **Matching and alerts:**
  - users are matched on role, location, experience and skills;
  - good matches arrive instantly on Telegram, with the company's logo card, a direct apply link and feedback
    buttons;
  - the rest come in an evening digest at 20:00 IST.
- **Telegram bot:**
  - onboarding in five steps, with an optional resume PDF whose contact details are removed before Gemini sees it;
  - `/jobs`, `/prefs`, `/skills`, `/upload`, `/pause`, `/stats`, `/delete`.
- **Recent matches:** open India jobs from the last 30 days, including older jobs analysed nightly
  ([#14](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/14)).
- **Kafka event bus** on Aiven, with an outbox relay and a dead-letter topic; an in-process bus for local runs.
- **Scheduling:** QStash-signed `/internal/tick`, `/internal/digest` and `/internal/maintenance`, with locks, board
  backoff and retention.
- **Public website:** `/`, `/live`, `/stats`, `/privacy`, `/status` and a JSON API.
- **Delivery:** CI on every pull request (unit and Testcontainers integration tests, image build and start), and
  deploys to Render from `main`.

### Changed
- Boards with a live India or remote job in the last week are checked every 3 minutes, and quiet ones every 9 to 30
  minutes. This keeps the app inside Render's 5 GB/month outbound allowance
  ([#18](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/18)).

### Fixed
- The production image's entrypoint ([#1](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/1)).
- Ticks no longer exhaust the 5-connection database pool
  ([#5](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/5)).
- Render no longer restarts the app while the database pool is busy
  ([#8](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/8)).

[Unreleased]: https://github.com/yuvrajtiwary-bitmesraece/earlybird/compare/v1.3.0...HEAD
[1.3.0]: https://github.com/yuvrajtiwary-bitmesraece/earlybird/compare/v1.2.0...v1.3.0
[1.2.0]: https://github.com/yuvrajtiwary-bitmesraece/earlybird/compare/v1.1.0...v1.2.0
[1.1.0]: https://github.com/yuvrajtiwary-bitmesraece/earlybird/compare/v1.0.0...v1.1.0
[1.0.0]: https://github.com/yuvrajtiwary-bitmesraece/earlybird/releases/tag/v1.0.0

# EarlyBird

[![CI](https://github.com/yuvrajtiwary-bitmesraece/earlybird/actions/workflows/ci.yml/badge.svg)](https://github.com/yuvrajtiwary-bitmesraece/earlybird/actions/workflows/ci.yml)
[![Deploy](https://github.com/yuvrajtiwary-bitmesraece/earlybird/actions/workflows/deploy.yml/badge.svg)](https://github.com/yuvrajtiwary-bitmesraece/earlybird/deployments/production)
[![Release](https://img.shields.io/github/v/release/yuvrajtiwary-bitmesraece/earlybird)](https://github.com/yuvrajtiwary-bitmesraece/earlybird/releases/latest)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

EarlyBird sends you a Telegram alert within minutes of a matching job going live on a company's careers page, with your match score and the skills you're missing.

**Sibling project:** [Fledgling](https://github.com/yuvrajtiwary-bitmesraece/fledgling) helps with the next step: free AI mock interviews tailored to the role and your resume, with scored feedback on every answer. EarlyBird finds the job, and Fledgling gets you ready for its interview.

> **Status:** live. Try the bot [@EarlyBirdJobsBot](https://t.me/EarlyBirdJobsBot) and the website <https://earlybirdjobs.netlify.app>, which run on Render's free tier (Netlify proxies that address to the app on Render; see [`deploy/netlify/`](deploy/netlify/README.md)) and watch about 1,200 companies that hire in India, remotely or abroad. What changed in each version is in [CHANGELOG.md](CHANGELOG.md) and the [releases](https://github.com/yuvrajtiwary-bitmesraece/earlybird/releases). The full design is in [docs/earlybird-spec.md](docs/earlybird-spec.md); design decisions and trade-offs are in [docs/interview-notes.md](docs/interview-notes.md).

## How it works

1. **Poll:** EarlyBird checks about 1,200 companies' Greenhouse, Lever, Ashby, Keka, Workday, Eightfold, Oracle Recruiting Cloud and Zoho Recruit job boards for new postings. Each board is checked as often as the India and remote tech jobs it posts are worth for the bytes a check costs (fresher jobs count three times), from every 3 minutes to every 45, within what Render's free bandwidth has left for the month (see [Scheduling](#scheduling-and-maintenance)).
2. **Tag:** each new posting gets its role, seniority, years of experience, location, work mode and skills. Gemini reads the ones that look like tech jobs in India or remote; keyword rules tag the others, and take over for all of them when Gemini is unavailable or the day's calls are used up.
3. **Match:** each posting is scored against every user's roles, locations, experience and skills.
4. **Alert:** good matches go out on Telegram at once, with **Apply** and feedback buttons; the rest arrive in a daily digest at 20:00 IST. On a day with nothing for the digest, a short note says how many new postings were checked, so a quiet day doesn't look like a stopped bot.

## Architecture

One Spring Boot app whose modules talk only through an `EventBus` interface. `EARLYBIRD_ROLES` decides which modules a process runs: on Render all of them run in one container. The same image could run each role as its own deployment, with no code change; that isn't set up.

```mermaid
flowchart LR
  Q[QStash cron] -->|signed POST /internal/tick| P[poller]
  P -->|eb.jobs.discovered.v1| E[enricher + Gemini]
  P -->|eb.jobs.closed.v1| M[matcher]
  E -->|eb.jobs.enriched.v1| M
  M -->|eb.alerts.requested.v1| N[notifier]
  N -->|sendMessage| T[Telegram]
  T -->|webhook| B[bot]
  P --> DB[(PostgreSQL)]
  E --> DB
  M --> DB
  N --> DB
  B --> DB
  N --> R[(Redis)]
  P --> R
  W[website] --> DB
```

## Stack

| Area | Choice |
|---|---|
| Runtime | Java 25 (virtual threads) |
| Framework | Spring Boot 4.2 |
| Database | PostgreSQL 17 (Supabase) via `JdbcClient` + Flyway, no ORM |
| Messaging | Kafka (Aiven) in production; an in-process bus locally |
| Cache / locks / rate limits | Redis (Upstash) |
| AI | Gemini API (`gemini-3.5-flash-lite`) |
| Tests | JUnit 5, AssertJ, Testcontainers, Awaitility, JaCoCo |
| CI | GitHub Actions |

## Run it locally (no Docker needed)

You need **JDK 25** only; the Maven wrapper downloads Maven itself.

1. Copy `.env.example` to `.env` and fill it in (database, a *dev* Telegram bot, Gemini key). `.env` is gitignored.
2. Start the app:
   ```bash
   ./mvnw spring-boot:run        # Windows: mvnw.cmd spring-boot:run
   ```
   The `local` profile is the default and reads `.env`. Locally the event bus is in-process (`EVENT_BUS=memory`) and jobs are scheduled inside the app (`SCHEDULER_MODE=internal`).
3. Check it: <http://localhost:8080/actuator/health/readiness> should say `UP`.
4. Talk to it: open your **dev** bot in Telegram and send `/start`. Locally the bot long-polls Telegram (`TELEGRAM_MODE=polling`), so no public URL is needed. Use a separate dev bot: a bot can have a webhook or be polled, never both, so polling the production bot would break production.

If a setting is missing or wrong, startup stops with a list of every problem, each naming the environment variable to fix.

## The Telegram bot

- **Before Start:** the bot has a profile photo (the logo: a bird crossing the sun as it rises behind snowy peaks, mirrored in a lake), a short description for its profile page and shared links, and a description in an empty chat. The two descriptions live in `Texts` and are published at startup with the command menu, only when they've changed. The photo and the empty-chat picture are drawn by `scripts/cards/OnboardingCards.java` into `docs/brand/` and applied once ([how](scripts/cards/README.md#the-bots-profile)).
- **Onboarding:** `/start` sends a welcome card with one button, **Set up my alerts**. The five steps then happen in that one message: roles, locations, experience, internships, and an optional resume PDF. Each answer edits the message into the next step, which has « Back from step 2 and shows the answers so far. Skipping the resume turns the message into "all set", which says whether open jobs that already match are on their way. Progress is stored in `bot_sessions`, so a restart mid-way loses nothing.
- **Commands:** `/jobs` (your top 5 open matches right now, with direct links and a Mock interview link for each), `/prefs`, `/skills` (`add Kafka, Docker` / `remove PHP`), `/upload`, `/pause`, `/unpause`, `/stats`, `/delete`, `/help`, `/cancel`. The admin chat also has `/admin` and `/admin_tick`.
- **Resumes:** the PDF is read in memory (first 5 pages). Emails, phone numbers, links, addresses and the name line are removed, and only then is the text sent to Gemini, which extracts skills, years of full-time experience, graduation year and suggested roles. Only those facts and the file's SHA-256 are kept; the file and its text are not. The consent text is shown before every upload. Resumes are read one at a time; one that waits 30 seconds for its turn is asked to try again in a minute (issue #56).
- **Resume reads:** each person gets 3 new resumes read a day, and everyone together 40 at once and then 100 a day, since each costs Gemini calls from the budget that also tags jobs. Sending the same file again costs nothing (issue #131). A PDF still being parsed after 20 seconds is abandoned, and no other is read until it ends, so a crafted file can't hold resume reading up (issue #141).
- **New users:** at most `NEW_USERS_PER_HOUR` (default 60) join in an hour, all together. Past that, `/start` asks them to come back in an hour, and nothing is stored about them (issue #56).
- **Header cards:** the main screens open with a 1200×600 card above the text, in navy, cloud grey and alpenglow pink, with the content on frosted glass and the question or point itself as the title: welcome, the setup step in progress (with a progress bar), "all set", skills, `/prefs`, `/jobs`, `/stats`, `/help` and the evening digest. Alerts show the company's logo card instead. During setup each step's card replaces the last one in the same message. The cards are PNGs in `static/cards/`, drawn by [`scripts/cards/OnboardingCards.java`](scripts/cards/README.md), and reach Telegram as a large link preview. Telegram fetches each one once per version (`?v=`) and caches it.
- **Production** uses a webhook (`POST /telegram/webhook`) checked with a secret header; duplicate deliveries are ignored, and each user's updates are handled in order.

## Job sources

| Platform | Endpoint | Trustworthy publish time | Notes |
|---|---|---|---|
| Greenhouse | `boards-api.greenhouse.io/v1/boards/{token}/jobs` | `first_published` (not `updated_at`, which changes on every edit) | Light list every check; descriptions only for new jobs. Company boilerplate blocks are dropped When `location` names only a way of working ("In-Office", "Hybrid"), the places come from a custom field such as "Job Posting Location" (issue #149, Cloudflare) |
| Lever | `api.lever.co/v0/postings/{site}?mode=json` | none (`createdAt` is when the draft was created, sometimes months earlier) | Descriptions included; requirement lists are put first so they survive the 3,000-character cut |
| Ashby | `api.ashbyhq.com/posting-api/job-board/{name}` | `publishedAt` | Descriptions included; unlisted jobs skipped |
| Keka | `{company}.keka.com/careers/api/jobs/default/active` | `publishedOn` (a placeholder `0001-01-01` means unknown) | Descriptions and an experience band included; no ETag, so checked every 10 minutes |
| Workday | `POST {tenant}.{wdN}.myworkdayjobs.com/wday/cxs/{tenant}/{site}/jobs` | `postedOn` ("Posted Today", "Posted 3 Days Ago"), to the day | MNCs' career sites (issue #110). Filtered to India by the site's own facets. A regular check reads only the newest page; one full India list a day closes jobs, each board's at its own time of day; descriptions come one call per new job. At most one call a second to Workday as a whole, slower after 429s (up to one every 4 s, easing back as calls are answered), one Workday board at a time per tick, and a pause on every Workday site after a 429: 2 minutes, doubling while 429s continue, at most 10 (issues #120, #124, [#226](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/226)). A full list a 429 cuts short keeps its pages and goes on from there at the next check, and describing keeps the jobs it got to. A tick takes on at most one never-checked Workday board, the newest, since its first check reads the whole India list (issues #155, #167). Boards a pause deferred come back over the next five ticks, not all in the second it ends (issue #167) |
| Eightfold | `GET {host}/api/pcsx/search?domain=…&location=India&sort_by=timestamp` | `postedTs`, to the second | Microsoft's careers site (issue #118), and Qualcomm's, Ericsson's, Lam Research's and Vodafone's (issue #135). The token is the site's host and the API's `domain` its last two labels; on Eightfold's own hosting (`vodafone.eightfold.ai`) it's the subdomain plus `.com`. India only, 10 jobs a page, newest first. Like Workday: a regular check reads until a job over a day old, one full list a day closes jobs, descriptions come one call per new job. The site's API wants its session cookie, so a session starts with its robots.txt |
| Oracle Recruiting Cloud | `GET {host}/hcmRestApi/resources/latest/recruitingCEJobRequisitions?finder=findReqs;siteNumber=…,selectedLocationsFacet={India}` | `PostedDate`, to the day; the exact time from each job's details | Oracle, Honeywell, American Express, Texas Instruments, Nokia, BNY, Emerson and 15 more (issue #150). India only, through the location facet; 25 jobs a page, newest first. Like Workday: a regular check reads until a job posted 2+ days ago, and a full list every 6 hours closes jobs and finds jobs that go live dated days back ([#224](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/224)); descriptions come one call per new job. Token `{siteNumber}.{host}`, e.g. `CX_45001.eeho.fa.us2.oraclecloud.com`; only `*.oraclecloud.com` hosts |
| Zoho Recruit | `GET {host}/jobs/Careers`, where the host is the company's `{name}.zohorecruit.in` or `.com` | `Date_Opened`, to the day | Indian IT and product companies (issue #195). One request reads the whole board: the page carries every job, description included, as JSON HTML-escaped into `<input id="jobs">`. Filled jobs can stay on the page with `"Publish":false`; they count as closed. Zoho's robots.txt allows only `/jobs/*` there, so nothing else is asked. No ETag and about 2 MB a page (360–500 KB gzipped), so checked at most every 15 minutes |

- **Seed list:** [`seed-boards.csv`](src/main/resources/boards/seed-boards.csv) has 906 companies that currently list jobs in India or remote jobs open to India. The first 130 were found by trying ~740 candidate companies on all three platforms, then checking each board's identity and job locations. The other 132 were added in issue #12, after production showed most new postings from the first 130 were outside India. They came from job-board searches by Indian city and role, and each has at least 3 open India jobs. Another 80 on Keka were added in issue #16. They were found among 718 probed subdomains, and each has at least 2 open India software jobs and a posting in the last 90 days. Issue #100 added 140 that post software, data and AI/ML roles: 71 on Greenhouse, 34 on Keka, 28 on Lever and 7 on Ashby. They were found among 12,785 tokens from older Common Crawl indexes, the Lever and Keka tokens the monthly discovery doesn't see, and searches. Together they had 3,283 open India or remote jobs on 2026-12-01, and each had at least one India or remote tech job. Issue #110 added 150 MNCs and their India tech centres on Workday, where most SDE1 and fresher roles are posted: NVIDIA, Walmart, Salesforce, Cisco, Intel, Visa, Mastercard, PayPal, Adobe and more. They were found in the Common Crawl index (CC-MAIN-2026-47) and among well-known names, and each had at least 3 software or data roles among its 20 newest India jobs. Issue #118 added Microsoft (189 open India jobs on 2026-12-02), whose careers site runs on Eightfold. Together they listed 10,242 open India jobs on 2026-12-02. Issue #135 added 12 more employers that post SDE 1 and fresher roles in India, after production showed only 16 new junior frontend, backend or full-stack jobs in India in a week. Four run their careers sites on Eightfold: Qualcomm (494 India jobs on 2026-12-02), Vodafone (326), Lam Research (121) and Ericsson (101). Eight are Indian tech startups on Keka, among them Chalo and Truemeds, each with an open SDE 1 role. Probing 162 well-known Indian tech employers on Greenhouse, Lever and Ashby found nothing new: most big Indian product companies run their own careers sites. Each row is `source,token,domain,company`; the domain is the company's website, used for its logo. It is loaded at startup (insert-if-absent; a changed domain is updated on existing boards). Issue #150 added 22 companies on Oracle Recruiting Cloud, a seventh source: Oracle, Honeywell, Emerson, Zensar, Nokia, Cummins, DP World, BNY, Texas Instruments, American Express and more, about 2,390 open India jobs on 2026-12-02. JPMorgan and Akamai also use it but turn bots away, so they're left out. Issue #149 added 213 MNCs and their India tech centres, found by probing companies' own careers pages for their job boards: 198 on Workday, 11 on Eightfold, 3 on Greenhouse and 1 on Ashby, among them UKG, Blackstone, Cloudflare, Genpact, UPS, GE Vernova, Hitachi, LSEG, PwC, NTT DATA, Nike and Red Hat (14,890 India jobs, 3,546 tech, on 2026-12-02). Companies whose careers sites are on SmartRecruiters (its robots.txt allows only LinkedIn), iCIMS, SuccessFactors, Taleo or their own sites aren't read. Issue #165 added agilon health (Workday), whose Associate Software Engineer roles in Gurgaon and Bangalore a user applied to without an alert; Akamai's careers site turns bots away, and Optum's (UnitedHealth Group, on Radancy and Taleo) isn't a platform EarlyBird reads yet. Issue #195 added 26 Indian IT and product companies on Zoho Recruit, an eighth source: NPCI, Yubi, Wissen, Algoleap, iLink Digital, Indium, Quadeye and more, with about 430 open India tech jobs on 2026-12-04. Recruiting and staffing firms on Zoho Recruit are left out, because their jobs name only "our client".
- **Board discovery** (issue #28) finds more companies every month:
  - [`discover.yml`](.github/workflows/discover.yml) runs `java -jar earlybird.jar --discover-boards`. It harvests Greenhouse, Ashby, Lever and Keka board tokens from the newest [Common Crawl](https://commoncrawl.org) URL indexes, then checks every board not yet watched with the poller's own parsers.
  - A board is kept if it lists at least one open tech job in India and at most 1,000 jobs in all.
  - Its name and website come from the platform's public pages. Ashby demo boards and boards that opt out of indexing are skipped.
  - Keepers go into [`discovered-boards.csv`](src/main/resources/boards/discovered-boards.csv), with a logo card each, and the workflow proposes them in a pull request.
  - The app loads that file like the seed list. A tick takes on at most 20 never-checked boards, so a big batch spreads over a few hours.
  - To keep a company out for good, add `source,token` to [`discovery-ignore.csv`](src/main/resources/boards/discovery-ignore.csv).
  - Measured on 2026-11-29: the last three indexes hold 10,144 tokens, and about 600 of them are companies with India tech jobs that weren't watched yet.
- **Check the list** (no database or web server needed):
  ```bash
  java -jar target/earlybird.jar --validate-boards     # writes reports/board-validation.csv
  java -jar target/earlybird.jar --discover-boards     # updates discovered-boards.csv, writes reports/discovery/
  ```
- **The first check of a board is a baseline:** jobs already on the board are stored (so closures can be detected) but not alerted. Only those the platform says were published in the last 48 hours go on to tagging.
- **Unchanged boards cost almost nothing:** each board's ETag is sent back as `If-None-Match`, and an unchanged board answers `304 Not Modified` with no body.

## Tagging, matching and alerts

- **Tagging:** a new posting waits in Postgres until it is tagged (its description is kept only until then). A worker claims up to 45 at a time (`FOR UPDATE SKIP LOCKED`, with a 5-minute lease in case it dies) and sends those worth it to Gemini, up to 15 a call as `p1`…`p15`, asking for schema-constrained JSON. Every field is validated and skills are normalized through [`skills.yaml`](src/main/resources/skills.yaml). Postings the model leaves out are retried once in a half-size batch.
- **Gemini only where it counts (issue #116).** A posting goes to Gemini only if it is located in India, remote or nowhere in particular, has a tech title, and isn't senior or staff+ by the keyword tagger's rules. That's about 1 in 10 new postings; the rest get keyword tags. Senior and staff+ jobs reach experienced users on those keyword tags (role, level, stated years, place and skills; issue #188), and the rest match nobody either way. Postings first seen over an hour ago, such as the nightly catch-up's, use Gemini only while more than 100 of the day's calls are left, so new jobs keep theirs. On 2026-12-01, before this, new postings went to Gemini one or two per call and the catch-up used up the day's 400 calls. The worker waits up to 45 seconds after a tick's first new job so the whole tick shares one call, and it leaves the day's last 20 calls for resumes (issue #129). Calls start at least 4 seconds apart; after a call fails on every retry, Gemini is paused for a few minutes instead of being retried each tick, and a 429 for Google's daily quota stops calls until it resets (issue #131).
- **Fallback:** when Gemini fails after 3 tries or the day's budget (`GEMINI_MAX_CALLS_PER_DAY`) is spent, a keyword tagger takes over, so alerts never wait on Gemini. Its rows are marked `tagger = fallback`. The admin hears once a day when the budget runs out, with the time it resets (midnight Pacific).
- **Matching:** each tagged posting is compared with every active user who chose its role. A posting must pass three filters: location (a chosen city, with Delhi NCR and Mumbai treated as regions, or remote in India or worldwide), experience, and internships only if wanted.
  - Experience: the job's level must suit your years (senior from 3–5 years, staff and manager jobs from 5–8, internships and new-grad jobs up to 2–3), then a stated minimum may be at most a year above yours (issue #188).
  - Score (0–100) = 65 × share of the posting's main skills you have (half, until you add skills) + 20 × experience fit + 15 × location fit.
  - Below 40: nothing. At or above your minimum (default 55): an instant alert. In between: the evening digest. Jobs found on a board's first check always go to the digest.
- **Alerts:** a short, plain card: the title in bold, company and place, then match %, experience and age, with the skills you have and the ones to learn. **Apply** and **Mock interview** buttons, then 👍 / 👎. Mock interview opens [Fledgling](https://ai-mock-interview-dev2.vercel.app/), EarlyBird's sibling, set up for that role (issue #96; `PREP_LINK_TEMPLATE` empty hides it).
  - **Company logo:** a sharp 1200×600 card (wordmark, or icon plus name) shown above each alert as a large link preview. Cards live in `src/main/resources/static/logos/` and are regenerated with [`scripts/logos/`](scripts/logos/README.md).
  - **No duplicates:** each alert is a row with a unique (user, posting) key, and it is claimed (`queued → sending`) before it is sent. A redelivered event or a re-run tick can't alert the same user twice about the same job.
  - **Limits:** a daily cap per user (default 10; past it, matches go to the digest), one message per second per chat, and 25 per second overall (Telegram's bulk limit is about 30).
  - **Failures:** Telegram 403 (the user blocked the bot) marks the user blocked; 429 and 5xx are retried.
- **Digest:** at 20:00 IST each user gets one message with their top 10 queued matches of the day.
- **Recent matches:** finishing onboarding or changing preferences sends the top 3 open matches posted in the last 30 days, so a new user doesn't start with silence.
- **Catch-up:** jobs already open when a board was first checked aren't analysed then. Each night, maintenance fetches descriptions for the open ones in India (posted in the last 30 days, or undated), at most 2,000 a night, so they can be tagged. They never trigger alerts; they feed recent matches and `/jobs`.
- **Redis is optional.** It holds the shared send rate, daily cap counters and a weekly "who's hiring freshers" ranking. With `REDIS_URL` empty, or Redis unreachable (then retried after 30 s), rates are limited in memory and caps are counted in Postgres.

## Events and Kafka

| Topic | Key | Producer → consumer group |
|---|---|---|
| `eb.jobs.discovered.v1` | posting id | poller → `eb-enricher` |
| `eb.jobs.enriched.v1` | posting id | enricher → `eb-matcher` |
| `eb.jobs.closed.v1` | posting id | poller → `eb-matcher` |
| `eb.alerts.requested.v1` | user id (one user's alerts stay in order) | matcher → `eb-notifier` |
| `eb.dlq.v1` | the original key | any consumer → `eb-admin` (admin notice) |

- **One interface, two buses.** `EVENT_BUS=memory` (the local default: in-process, nothing to install) or `EVENT_BUS=kafka` (production, on Aiven's free plan). Modules only call `EventBus.publish` and `subscribe`.
- **At-least-once delivery, no duplicates for users:**
  - The producer waits for every in-sync replica (`acks=all`, idempotent, zstd).
  - A consumer commits an event's offset only after its handler, and the handler's database transaction, has finished. After a crash the event comes again, and consumers skip what they've already handled: `processed_events` for the matcher, the alert's status for the notifier, the database queue for the tagger.
- **Failures:** retried after 1 s, 5 s and 30 s, then written to `eb.dlq.v1` with the error, the attempt count and the original message (base64). Malformed events go there at once. The admin gets a Telegram notice (at most one per topic per day), and `/admin` shows the count.
- **Outbox relay:** producers write Postgres first and mark a row published only once Kafka has confirmed its event. At the end of every tick the relay publishes whatever is still unmarked: postings and tags over a minute old, and instant alerts still queued after 2 minutes.
- **When Kafka is down** (for example, Aiven powered the free service off), the app keeps running:
  - Health says `DEGRADED` (HTTP 200). Readiness is unaffected, so the platform doesn't restart the app.
  - Events wait in Postgres, and publishing fails at once instead of waiting on timeouts.
  - The admin is told after 5 minutes, and the relay catches up when Kafka is back.
- **Topics are created by hand** (auto-creation is off). Startup logs a clear error naming any that are missing.
- **Setting up Aiven** (free, no card):
  1. Create a Kafka service on the Free tier, and its five topics with 2 partitions each.
  2. Download the CA certificate, access certificate and access key into a folder.
  3. Put the service URI in `.env` as `KAFKA_BOOTSTRAP_SERVERS`.
  4. Run `java scripts/KafkaPemsToEnv.java <folder>`. It checks the files belong together and writes them into `.env` as one-line PEM text (no keystore files), printing only OK/FAIL.
- **Dev and prod share Aiven's single free service.** Outside production, consumer groups carry the environment's name (`dev.eb-matcher`), so a laptop can't take events away from production. Once production is live, run dev on the in-process bus anyway.

## Website and public API

Read-only and no login, in the bot's navy and alpenglow look. The only JavaScript is a short script on `/live` (issue #94) that applies filters as they change and refreshes the list without wiping a half-typed search: every 3 minutes, as often as boards are checked, and not after 30 minutes without a click, key or scroll (issue #234). Without it, the page still works. Times are shown in IST.

**Limits (issue #56).** The service runs on Render's free plan, which suspends it past 5 GB of outbound traffic a month. The board checks take what the month has left (see [Scheduling](#scheduling-and-maintenance), issue #243). The website:
- **Per address:** pages and the API allow a burst of 60, then 1 a second. Card and logo images allow a burst of 30, then 1 every 10 seconds. Over that: `429` with `Retry-After`. Telegram's preview fetcher, which downloads each new card and logo, skips the image limit but counts toward the daily budget, so a burst of alerts keeps its logos.
- **Everyone together:** about 20,000 page views and 500 images a day, with bursts on top. Past that: `503`, and the admin is told once a day.
- **Bytes (issue #143):** Tomcat counts what each response really sends, after compression, and the website gets 40 MB a UTC day (at most about 1.2 GB a month, beside the job checks' share of the 5 GB). Past it: `503` until midnight UTC. Normal traffic is a few MB a day.
- **Database (issue #143):** the website runs at most 2 database queries at once, so a burst of different `/live` searches can't take the connections the job checks need. Another waits up to 2 seconds, else `503`; cached pages never wait.
- **Request bodies (issue #143):** over 1 MB is refused with `413` on every path, before the webhook or a job endpoint reads it.
- **Never limited:** Telegram's webhook, `/internal/*` and `/actuator/*`.
- **Logo tiles:** the small company logos in job lists (`/logos/mini/`, about 3 KB each, issue #94) count as pages, not images. A list shows up to 50 of them at once, which the image limits would refuse on a first visit.
- **Caching:** versioned images are cached for a year (`immutable`), and the stylesheet for a day.
- **Counts:** refusals show in `/actuator/prometheus` as `earlybird_web_refused_total`.

| Page | Shows |
|---|---|
| `/` | the pitch with Get alerts on Telegram, Browse live jobs and Explore Fledgling, an example alert, live numbers (new postings in 24 h, open tech roles, p95 delivery time), the 5 newest tech jobs, a feature grid, 4 steps, and Fledgling for practicing the interview |
| `/live` | the newest open postings, 100 a page with older pages behind (issue #169), with each company's logo (or its role's icon), filtered by role, place (India, remote), level (fresher-friendly, internships, junior, mid-level, senior, staff and above) and a search: `?role=backend&where=india&level=fresher&q=java`. Every job has a **Practice** link to a Fledgling mock interview for it. The first page refreshes every 3 minutes while it's being used |
| `/stats` | 14 days of postings and alerts (SVG bars), p50/p95 latency, alert relevance, top hiring companies, top skills in fresher-friendly jobs |
| `/status` | database, Redis and Kafka status, the last successful check, Gemini budget left, the month's bandwidth and how long a wanted job waits |
| `/privacy` | what's stored, Gemini processing, retention, `/delete` |
| `/api/public/stats`, `/api/public/postings` | the same data as JSON, GET only, CORS open ([docs/api.md](docs/api.md)) |

- **Latency** (spec 3.13): *delivery* is alert sent − job first seen. *Published → alert* uses Greenhouse's and Ashby's publish times; Lever doesn't give a trustworthy one. Both count only instant alerts sent within an hour of the job being found, so "recent matches" for older jobs don't look like slow delivery.
- **Light by design:** data is cached for 60 s, responses are gzipped, there are no fonts or trackers, and pages are 1–22 KB.
- **Security headers:** CSP `default-src 'self'` (no inline script or style) with `frame-ancestors 'none'`, plus `nosniff` and a strict referrer policy.

## Scheduling and maintenance

| Endpoint | When (QStash schedule) | Does |
|---|---|---|
| `POST /internal/tick` | every 3 minutes | plans check intervals, checks boards that are due (at most 300), then runs the outbox relay |
| `POST /internal/digest` | 20:00 IST | sends the daily digests |
| `POST /internal/maintenance` | 03:30 IST | retention cleanup, re-enables disabled boards that answer again |

- **Signed calls only.** Each call must carry QStash's `Upstash-Signature`, a JWT checked against the current or the next signing key, for exactly this URL, not expired, and with a matching body hash. Anything else gets **401**.
- **202 at once, work in the background.** A valid call takes the job's lock and answers `202` with `started`, or `skipped` if the previous run still holds the lock. Overlapping ticks can't happen.
- **Locks:** Redis `SET NX PX`, released only by its owner. When Redis is off or down, a Postgres advisory lock takes over; Postgres frees it if the process dies. A run gives its lock back as soon as shutdown starts, and renews its lease every third of it while it runs, so the tick's lease is only 3 minutes: an instance killed mid-tick blocks the next tick for 3 minutes at most (issue #228).
- **Locally** (`SCHEDULER_MODE=internal`), the same jobs run on timers inside the app, through the same locks.
- **Check intervals follow the jobs (issue #18).** Render's free plan includes 5 GB of outbound traffic a month, and database queries and API calls count. Checking all 342 boards every 3 minutes measured ~7 MB/h (~5.2 GB/month) for about one new job an hour. So at the start of every tick, boards with a live India or remote job in the last 7 days keep their fastest interval (3 minutes; Keka 12), and the rest are checked every 9 minutes, or less often down to every 30 when `POLLER_CHECKS_PER_HOUR` (default 3,000, ~2.9 GB/month) needs it. Intervals are whole 3-minute ticks, because a board is due at most 30 s early: a 10-minute interval would really mean 12. `ADAPTIVE_SCHEDULING=false` checks every board at its fastest interval.
- **Fresher boards first (issue #100).** Only tech jobs make a board hot; a sales job doesn't. Boards with a fresher-friendly, junior, new-grad or intern tech job in India or remote (open now, or first seen in the last 30 days) form a top tier with up to 30% of the budget, then hot boards, then quiet ones. On 2026-12-01: 117 fresher, 63 hot, 443 quiet boards; fresher and hot every 6 minutes, quiet every 21 (was 27), ~2,540 checks an hour.
- **Value per byte, inside the month's 5 GB (issue #243).** On 2026-12-22 Render showed 4.52 of the month's 5 GB used, at ~6 MB/h: the service would have been suspended around the 26th. A board is now worth the India or remote tech jobs it posted in the last 30 days (entry-level ones three times), and is checked at a rate proportional to √(worth ÷ the bytes a check costs): a Greenhouse, Lever or Ashby check sends a fraction of a kilobyte, a Keka, Workday or Zoho check several. That gives today's freshness for under half the bytes. A **bandwidth governor** counts what the container really sends (`/proc/self/net/dev`), keeps the month's total in `egress_months`, and every 9 minutes moves the checks' byte budget toward what the rest of the UTC month allows (98% of `EGRESS_MONTHLY_MB`, default 5000). A short month slows quiet boards first, past 6 hours if it must, and in the last 1% every board to about once a day and no nightly catch-up, but never a suspended service. `/status` shows the month's bytes, the rate now and allowed, and the wait. A changed list also sends its job ids to the database once instead of three times, and idle Kafka consumers ask the brokers about 65% less often. *Changed on 2026-12-22 (issue #245): the governor counts what Render bills, the data and not the packets around it. Render's graph showed 1.32 MB for an hour in which the kernel counted 2.40 MB sent: each of ~12,000 packets an hour carries ~66 bytes of headers, many carry no data at all (acknowledgements of downloads), and Render's own ~840 health checks an hour never reach the internet. So each packet's least possible headers (IPv4 and TCP, plus Ethernet) come off, and so do the health-check answers, counted exactly by a Tomcat access log. The Kafka monitor asks once a minute with one request, and idle consumer fetches wait 2 minutes.* *Changed on 2026-12-22 (issue #247): for 19:00–20:00 UTC the count was 1.88 MB and Render's bill 1.45 MB, while the parts the app knows about came to ~0.8 MB an hour. To find the rest, the app counts the bytes it writes to its sockets by destination with the JVM's flight recorder (`earlybird.network.socket.sent.bytes{peer}`: database, Kafka, Redis, each job platform, Gemini, Telegram, answers to requests); the governor keeps its count until that comparison says otherwise. Seed loading reads the stored boards first and writes only new boards and changed domains, instead of ~2,300 statements (~0.35 MB) on every start.* *Changed on 2026-12-22 (issue #249): the socket counts found both. A metrics scrape left the container as ~220 KB of plain text (Render's edge compresses it to the ~13 KB it bills), and two scrapes in the 19:00 hour were exactly the 0.43 MB between the governor's count and Render's bill; plain text is now gzipped by the app. The database is the largest real part, ~0.8–1.0 MB an hour: the pool now keeps its five connections for 2 hours and prepares statements on first use, so they stop sending their SQL text again.* *Changed on 2026-12-22 (issue #251): in the first clean hour after that, the database was 528 KB/h (from 800–1,000) and Kafka 356 KB/h; new-job events no longer carry the description, which their only reader takes from the database (~40 KB/h).* *Changed on 2026-12-23 (issue #253): most of that database traffic was descriptions, ~5.7 KB for each of ~55 new jobs an hour, so they're now stored deflated (~45% of the size). The first check of each board after a restart (10 deploys on 2026-12-22) reads the board's open jobs instead of sending its whole list to be looked up, which cost ~1.3 MB over the following day.* *Changed on 2026-12-23 (issue #255): with the budget up, ~165 checks an hour made the database 858 KB/h, ~2.9 KB a check, mostly every listed id sent to mark them seen. When the board's open jobs are known exactly, a check now sends only the ids that left the list and the stored ones that came back.*
- **Failing boards back off:** the n-th failure in a row waits the board's check interval × 2^(n−1) (3, 6, 12… minutes for a 3-minute board), at most an hour. The 20th disables the board; maintenance re-enables it if it answers again. A 429 backs a board off the same way but never disables it, since Workday's limit covers all its sites, not the board that met it ([#226](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/226)). Board failures are only logged (issue #114), since one company's board going quiet is routine; `/admin` lists failing boards on request. A board its source didn't ask, because the source is pausing after a 429, isn't a failure: it is simply due again when the pause ends (issue #124).
- **A flood of "new" jobs** (issue #145): a regular check that finds more than 100 new jobs, over half of what it listed, most likely saw the site change its job ids. It's stored like a baseline: only jobs posted in the last 48 hours are described and announced.
- **Database size** (issue #145): maintenance reads it nightly. Above 400 MB the admin is told; above 450 MB closed jobs are kept 30 days (the repost window, issue #193) instead of 60, so it stays under Supabase's free 500 MB.
- **Admin notices** cover 3 failed ticks in a row (EarlyBird itself can't reach anything).
- **Crashes are visible (issue #54).**
  - Every start of the app is recorded in `app_runs`, and a graceful shutdown marks its run stopped. Five minutes after a start (past a deploy's overlap), a previous run that never stopped means the process died (out of memory, killed). The admin hears so, at most once a day.
  - A tick still `running` 10 minutes after it started is marked `failed` (issue #7).
  - `/actuator/prometheus` answers only with `Authorization: Bearer $METRICS_TOKEN`, and 404 when it's unset. It includes `process_memory_rss_bytes`, the resident memory a container's limit counts, and `earlybird_source_calls_total{platform,outcome}` with `earlybird_source_body_bytes_total{platform}`: every call to a job board, by platform (`myworkdayjobs.com`, `greenhouse.io`...), and what it sent back (issue #233).
- **Retention:** closed postings after 60 days, alerts after 180, processed events after 7, Telegram updates after 2, ticks after 30, and untagged descriptions after 7.

## Tests

```bash
./mvnw verify
```

- **Unit tests** (`*Test`) always run.
- **Integration tests** (`*IT`) start the whole app against a real Postgres in Docker (Testcontainers), and `KafkaPipelineIT` adds a real Kafka (`apache/kafka`) with `EVENT_BUS=kafka`. Without Docker they are skipped, so they skip on a laptop without Docker and always run in CI. CI fails if they were skipped.
- Coverage: `target/site/jacoco/index.html` (also uploaded by CI).

## Measured numbers

| Date | What | Result | Environment |
|---|---|---|---|
| 2026-11-24 | Startup, schema already migrated | 7.3 s | Laptop, JDK 25, app in India talking to Supabase in Singapore |
| 2026-11-24 | Memory after startup (RSS) | 231 MB | Same, `-Xmx300m -XX:+UseSerialGC` |
| 2026-11-24 | `--validate-boards`, 130 boards | 10 s, 130/130 valid | Laptop |
| 2026-11-24 | First tick (baseline of 130 boards) | 33 s; 16,336 jobs stored, 295 sent on for tagging; 0 failures | Laptop → live boards + Supabase Singapore |
| 2026-11-24 | Steady-state tick | 17 s; 129 of 130 boards answered 304 Not Modified | Same |
| 2026-11-24 | Peak memory during the baseline tick (RSS) | 321 MB | Same, `-Xmx300m` |
| 2026-11-24 | New jobs detected in the first hour after the baseline | 9 (0 failures); a Stripe job published at 17:46 was found at 17:46 | Laptop, ticks every 3 min |
| 2026-11-24 | One resume through Gemini (`gemini-3.5-flash-lite`) | ~1.6 s, ~1,200 input tokens | Real API call, synthetic resume |
| 2026-11-24 | Tagging the backlog from the baseline plus new jobs | 275 postings in 20 batches. Gemini answered 4 batches (47 postings); 16 got 503 "high demand" after 3 tries and went to the keyword fallback | Laptop → Gemini API, IST evening |
| 2026-11-24 | Memory with every module running (poller, tagging, matcher, notifier, bot) | 253 MB peak working set | Laptop, `-Xmx300m -XX:+UseSerialGC` |
| 2026-11-24 | New postings, 18:45–20:00 IST | 16 new jobs, all senior or non-technical, so 0 matches (correct) | Laptop, ticks every 3 min |
| 2026-11-27 | Startup with `EVENT_BUS=kafka` | 19.8 s; all 5 topics found, 4 consumer groups assigned partitions within 7 s | Laptop → Aiven free Kafka (Asia Pacific), client-certificate TLS |
| 2026-11-27 | First tick after a two-day gap | 579 new postings in 53 s; 554 published to Kafka (the rest were reposts) | Same |
| 2026-11-27 | Job first seen → instant alert sent, through Kafka | 18 s, 18 s and 27 s for the first three real alerts | Same; Gemini tagging 15 per call |
| 2026-11-27 | Memory with every module and Kafka | 248 MB working set, 373 MB peak during the 579-posting catch-up, 74 threads | Same, `-Xmx300m -XX:+UseSerialGC` |
| 2026-11-27 | `/internal/*` with tokens signed by the real QStash keys | unsigned / wrong key / token for another URL: 401; signed tick: 202 started; a second tick while it ran: 202 skipped; maintenance: 202, deleted 13 old Telegram updates | Laptop, `SCHEDULER_MODE=external`, Postgres advisory lock through the Supabase session pooler |
| 2026-11-27 | Tick with 124 of 130 boards unchanged | 25.6 s; 3 new postings, 62 closed | Same |
| 2026-11-27 | Website against the dev database | All pages 200; largest 22 KB before gzip; API numbers matched independent SQL (130 boards, 582 postings in 24 h, per-day counts, top companies) | Laptop, web role only |
| 2026-11-27 | Kafka unreachable at startup | App started (14.6 s), health `DEGRADED`, readiness `UP`, one log line per outage | Laptop, Kafka pointed at a closed port |
| 2026-11-29 | Outbound bandwidth, every board every 3 minutes | ~7 MB/h (~5.2 GB/month, over the 5 GB free allowance): ~5,550 board checks/h at ~1.3 KB each, finding ~1 new job/h; 18 of 342 boards had a live India or remote job in the last week | Production: Render Metrics + the `ticks` table |
| 2026-11-30 | Memory 3–5 min after a deploy | 292 MB resident; heap 61 MB used of 108 MB committed (ceiling 298 MB); metaspace 94 MB, class space 13 MB, code cache 15 MB; 51 threads; GC overhead 1.3%. The heap ceiling plus ~120 MB outside it could pass 512 MB, so it went down to 40% ([#63](https://github.com/yuvrajtiwary-bitmesraece/earlybird/issues/63)) | Production, `/actuator/prometheus`, `MaxRAMPercentage=60` |
| 2026-12-03 – 12-04 | Memory as the app runs, after [#64](https://github.com/yuvrajtiwary-bitmesraece/earlybird/pull/64) | 295 MB resident after 9 minutes (heap 85 MB used, 125 MB outside it: metaspace 95, class space 13, code cache 17; 53 threads; GC overhead 0.15%), 300 MB after 18 minutes, 391 MB after 69 minutes. The heap fills toward its 199 MB ceiling before a full collection, and the collector keeps the memory it has taken, so resident memory levels off near the ceiling plus what's outside the heap: about 400 MB of 512. Each deploy restarts the instance, several times a day, so 69 minutes is the longest run measured | Production, `/actuator/prometheus`, `MaxRAMPercentage=40`, `MALLOC_ARENA_MAX=2` |
| 2026-12-22 | Outbound bandwidth by part, before issue #243 | ~5.9 MB/h warm on Render's hourly graph (4.52 of 5 GB used by the 22nd): board checks ~2.4 MB/h, Kafka ~0.85 (each idle consumer ~600 requests/h), database ~1.0 (job-id arrays ~0.8), the rest ~1.7; a Keka check ~2.5 KB sent, a Greenhouse 304 on the shared connection ~0.25 KB | Render billing page and hourly graph, Prometheus, `pg_stat_statements`, a laptop probe against the network counter |
| 2026-12-22 | The kernel's count against Render's bill (issue #245) | 16:00–17:00 UTC: kernel 3.88 MB, Render 1.50 MB (1.46 service-initiated, 0.04 HTTP responses); 17:00–18:00: kernel 2.40 MB, Render 1.32 MB. At the checks' minimum: ~1,340 database statements, ~840 health checks and ~12,000 packets an hour. Kernel count less ~66 bytes a packet and the health checks' ~0.35 MB ≈ Render's figure | Production: Render's metrics page, Prometheus, `pg_stat_statements` |
| 2026-12-22 | The governor's count against Render's bill after issue #245, and what each part sends (issue #247) | 19:00–20:00 UTC: count 1.88 MB, Render 1.45 MB (1.38 service-initiated, 0.07 HTTP responses); 20:00–21:00: count 1.57 MB. Bytes written to the socket, measured with the flight recorder: a job board request on a new TLS connection ~0.8 KB, on a reused one ~0.16 KB, a Workday page ~0.34 KB; a database statement 110–450 B, a new database connection ~1.1 KB. Known parts an hour: Kafka ~0.2 MB, database ~0.25, board checks ~0.15, Gemini, Telegram and Redis ~0.07, answers 0.07: ~0.8 MB | Production and laptop (JDK 25 flight recorder against the real boards and the production database pooler, read-only) |
| 2026-12-22 | Socket bytes by peer, the first production hour after issue #247 | 21:38–22:00 UTC (just after a deploy), KB/h: database 998 (~1,600 writes, ~640 B each), answers 852 (health checks 315), other 283 (mostly Kafka, whose brokers Aiven names by IP), Workday 151, Gemini 86, Greenhouse 72, Ashby and Lever 16 each, Redis 9. A metrics scrape: ~220 KB written by the app, ~13 KB at Render's edge. Laptop, against the dev database: a health-check answer 347–356 B by both counts | Production; laptop (JDK 25) |


## Project layout

```
src/main/java/io/github/yuvrajtiwary/earlybird/
  config/       typed configuration, roles, @ConditionalOnRole
  common/       UUID v7 ids, rate limiter, city names, Redis guard and Redis rate limiter
  events/       EventBus interface, envelope, in-memory and Kafka buses, Kafka monitor, outbox relay, payloads
  sources/      Greenhouse / Lever / Ashby clients, HTTP client, seed list, board validator
  poller/       per-board check (diff, baseline, reposts, empty guard), tick
  enrich/       Gemini client and daily budget, batch tagger, fallback tagger, tagging worker, skill vocabulary
  matching/     match rules (filters, score, routing), matcher, recent matches
  alerts/       notifier, message format, daily caps, digest
  profiles/     resume pipeline (PDF text, contact stripping, Gemini), profile service
  telegram/     Bot API client, webhook + polling, onboarding, commands, feedback buttons, admin
  ops/          QStash verifier, /internal/* endpoints, locks, jobs, maintenance, admin notices
  web/          public pages, JSON API, cached stats, security headers
  persistence/  JdbcClient repositories and table records
src/main/resources/db/migration/   Flyway migrations
src/main/resources/boards/         seed-boards.csv
src/main/resources/skills.yaml     canonical skill names and aliases
src/main/resources/prompts/        Gemini system instructions
src/main/resources/templates/      Thymeleaf pages; static/style.css
src/test/resources/fixtures/       real API responses used by the parser tests
scripts/KafkaPemsToEnv.java        Aiven's certificate files → .env
scripts/logos/, scripts/cards/     render the alert logo cards and the bot's header cards
docs/brand/                        the bot's profile photo and empty-chat picture
deploy/netlify/                    the earlybirdjobs.netlify.app proxy to the app on Render
.github/                           CI, deploy and release workflows, issue and PR templates, Dependabot
```


## Releases and deployments

- **Versions** follow [Semantic Versioning](https://semver.org/). The version is `<revision>` in `pom.xml`, and [CHANGELOG.md](CHANGELOG.md) has a section for each one. CI fails if the version has no section.
- **Every push to `main`** that passes CI is deployed by `deploy.yml`:
  - it builds the image with the commit baked in and pushes it to `ghcr.io/yuvrajtiwary-bitmesraece/earlybird`;
  - it triggers Render's deploy hook with that exact tag, then waits until production's `/actuator/info` reports the commit;
  - deploys show under the repository's [Deployments](https://github.com/yuvrajtiwary-bitmesraece/earlybird/deployments/production), failed ones too.
- **A new version is released** after a verified deploy. If `v<version>` isn't tagged yet, the workflow tags the commit, publishes a [GitHub Release](https://github.com/yuvrajtiwary-bitmesraece/earlybird/releases) with the changelog section, and tags the image `:<version>`.

## Contributing

Contributions are welcome:
- companies to watch;
- new job sources;
- fixes, tests and docs.

Start with [CONTRIBUTING.md](CONTRIBUTING.md) and the [good first issues](https://github.com/yuvrajtiwary-bitmesraece/earlybird/labels/good%20first%20issue). Please follow the [code of conduct](CODE_OF_CONDUCT.md), and report security problems privately as described in [SECURITY.md](SECURITY.md).

## License

[MIT](LICENSE)

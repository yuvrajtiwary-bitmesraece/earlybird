# Contributing to EarlyBird

Thanks for wanting to help! EarlyBird tells job seekers in India about new tech jobs minutes after they go live on a
company's careers page. Useful contributions include:

- companies to watch;
- new job sources;
- bug fixes, tests and docs;
- better matching for freshers.

If this is your first contribution, look for issues labelled
[`good first issue`](https://github.com/yuvrajtiwary-bitmesraece/earlybird/labels/good%20first%20issue).

By taking part you agree to follow the [code of conduct](CODE_OF_CONDUCT.md). To report a security problem, see
[SECURITY.md](SECURITY.md); please don't open a public issue for it.

## Ground rules

These shape most design decisions, so they're worth knowing before you write code:

- **Free tiers only.** Production runs on one Render free instance: 512 MB of RAM, a tenth of a CPU, and **5 GB of
  outbound traffic a month**, which includes database queries and API calls. It also uses Supabase's free Postgres,
  Aiven's free Kafka and Gemini's free tier (400 calls a day). A change that adds steady traffic, memory or Gemini
  calls needs numbers in its pull request.
- **Privacy.**
  - Never log personal data: names, chat ids, resume text or skills.
  - Resumes are read in memory and only the extracted facts are kept.
  - Never commit secrets; `.env*` files are gitignored.
- **Be polite to job boards.** Use public APIs only, send ETags where the platform supports them, respect
  `robots.txt`, and don't scrape sites whose terms forbid it.
- **No new dependency without a reason.** Mention it in the issue first.

## Get it running

You need **JDK 25**; the Maven wrapper fetches Maven. Docker is optional.

1. Fork the repository and clone your fork.
2. Copy `.env.example` to `.env` and fill it in. You need a Postgres database (a free Supabase project works), a
   **separate dev Telegram bot** from @BotFather, and a Gemini API key. The README's
   [Run it locally](README.md#run-it-locally-no-docker-needed) section explains each setting.
3. Run `./mvnw spring-boot:run` (on Windows, `mvnw.cmd spring-boot:run`) and send `/start` to your dev bot.

## Tests

```bash
./mvnw verify
```

- **Unit tests** (`*Test`) run anywhere.
- **Integration tests** (`*IT`) start the whole app against Postgres (and Kafka for one test) in Docker through
  Testcontainers. Without Docker they're skipped locally. CI always runs them and fails if any were skipped.
- Every behaviour change needs a test. Parser changes need a fixture: a trimmed, real API response in
  `src/test/resources/fixtures/`.

## Making a change

1. **Open or pick an issue, and wait to be assigned.**
   - Comment that you'd like to work on it, and start once a maintainer has assigned it to you. That way two people
     never do the same work.
   - If someone has already asked for it, or it's assigned, pick another one.
   - If you stop, say so on the issue so someone else can take it.
   - For anything larger than a small fix, agree on the approach in the issue first.
2. **Branch** from `main`: `feat/<short-name>`, `fix/<short-name>` or `docs/<short-name>`.
3. **Commit in small steps.**
   - Each commit should compile and pass its tests.
   - Write the subject in the imperative ("Add Workable as a job source"), under about 72 characters.
   - In the body, explain *why*, and end with `Refs #<issue>`.
4. **Open a pull request** with `Closes #<issue>` and fill in the template. Keep it to one topic.
5. **CI must be green.** `main` only accepts pull requests whose checks pass, and they're merged with a merge commit
   (no squash), so your commits stay in history.

### Code style

- Match the code around you: records, `JdbcClient` with plain SQL (no JPA), constructor injection, and small classes
  with one job.
- Comments explain *why* something is the way it is, not what the next line does.
- Configuration goes through `EarlyBirdProperties`. Validate new settings there, and add them to `.env.example`, the
  README and the spec's environment table.
- `.editorconfig` covers whitespace: 4 spaces for Java, LF line endings, and a 120-character line limit.

## Common contributions

### Watch a new company

Board discovery (issue #28) adds most companies by itself: once a month it proposes every board on Greenhouse, Ashby, Lever or Keka that has open tech jobs in India. Add one by hand when discovery misses it, for example because Common Crawl hasn't seen its board yet:

1. Find the company's board on Greenhouse, Lever, Ashby, Keka, Workday, Eightfold, Oracle Recruiting Cloud or Zoho
   Recruit. The token is the part of the board URL after the host, or the Keka subdomain. For Workday it's
   `{tenant}.{wdN}.{site}` from `https://{tenant}.{wdN}.myworkdayjobs.com/{site}`, e.g.
   `nvidia.wd5.NVIDIAExternalCareerSite`. For Eightfold it's
   the careers site's host, e.g. `apply.careers.microsoft.com`, or `vodafone.eightfold.ai` on Eightfold's own hosting.
   For Oracle Recruiting Cloud it's `{siteNumber}.{host}` from
   `https://{host}/hcmUI/CandidateExperience/en/sites/{siteNumber}`, e.g. `CX_45001.eeho.fa.us2.oraclecloud.com`.
   For Zoho Recruit it's the careers site's host, e.g. `acme.zohorecruit.in` from
   `https://acme.zohorecruit.in/jobs/Careers`.
2. Add a row to `src/main/resources/boards/seed-boards.csv` (`source,token,domain,company`), keeping the file sorted
   by company.
3. Check it answers:
   ```bash
   ./mvnw -q -DskipTests package
   java -jar target/earlybird.jar --validate-boards
   ```
4. Add its logo card with the script in [`scripts/logos/`](scripts/logos/README.md). `LogoCardsTest` fails without
   one.

### Add a job source

1. Implement `JobSource` in `sources/`. Stream the response, keep descriptions only for new jobs, and turn the
   platform's publish time into an `Instant` only if it's trustworthy.
2. Save trimmed real responses as fixtures and write a parser test.
3. Add the value to the `Source` enum, with a Flyway migration for the `boards` and `postings` check constraints.
4. Document it in the spec's source table and the README.

## Versions and the changelog

EarlyBird follows [Semantic Versioning](https://semver.org/). The version is `<revision>` in `pom.xml`, and
[CHANGELOG.md](CHANGELOG.md) has a section for each version.

- **Every pull request** that changes what users or operators see adds a line under `## [Unreleased]` in
  CHANGELOG.md.
- **To release,** a maintainer bumps `<revision>` (patch for fixes, minor for features, major for breaking changes)
  and renames `[Unreleased]` to `## [x.y.z] - YYYY-MM-DD`. CI fails if the version has no section.
- **After the bump is merged and deployed,** the deploy workflow checks that production runs it, then tags `vx.y.z`,
  publishes a GitHub Release with that section, and tags the Docker image `:x.y.z`.

## Questions

Open an issue, or comment on the one you're working on. Thanks for helping people hear about jobs early!

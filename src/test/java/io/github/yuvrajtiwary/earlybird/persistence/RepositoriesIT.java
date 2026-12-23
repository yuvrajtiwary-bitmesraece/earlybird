package io.github.yuvrajtiwary.earlybird.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yuvrajtiwary.earlybird.common.Ids;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTags.EmploymentType;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTags.RemoteScope;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTags.Seniority;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTags.Tagger;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTags.WorkMode;
import io.github.yuvrajtiwary.earlybird.poller.CatchUp;
import io.github.yuvrajtiwary.earlybird.support.IntegrationTest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Round trips through every repository against real Postgres. Each test uses fresh rows, so order doesn't matter. */
@IntegrationTest
class RepositoriesIT {

    // Microsecond precision, like timestamptz, so values survive the round trip unchanged.
    private static final Instant NOW = Instant.parse("2026-11-24T08:30:00.123456Z");
    private static final AtomicLong TELEGRAM_IDS = new AtomicLong(1_000_000);

    @Autowired JdbcClient jdbc;
    @Autowired BoardRepository boards;
    @Autowired PostingRepository postings;
    @Autowired PostingTagsRepository tags;
    @Autowired UserRepository users;
    @Autowired ProfileRepository profiles;
    @Autowired BotSessionRepository sessions;
    @Autowired AlertRepository alerts;
    @Autowired ProcessedEventRepository processedEvents;
    @Autowired TelegramUpdateRepository telegramUpdates;
    @Autowired TickRepository ticks;
    @Autowired EgressRepository egress;

    private Board newBoard() {
        String token = "board-" + UUID.randomUUID();
        assertThat(boards.insertIfAbsent(Source.GREENHOUSE, token, "ExampleCo")).isTrue();
        return boards.find(Source.GREENHOUSE, token).orElseThrow();
    }

    private Posting newPosting(Board board) {
        var posting = new Posting(Ids.newId(), board.id(), board.source(), "ext-" + UUID.randomUUID(),
                "https://boards.example.com/jobs/1", "Backend Engineer I", "ExampleCo", "Bengaluru, India",
                List.of("Engineering", "Platform"), null, NOW, NOW, 0, null, "hash-1", "Build APIs in Java.",
                false, null, false);
        assertThat(postings.insertIfAbsent(posting)).isTrue();
        return posting;
    }

    private User newUser() {
        long telegramId = TELEGRAM_IDS.incrementAndGet();
        return users.create(telegramId, telegramId, "Asha", "asha_dev", NOW);
    }

    private Alert alert(User user, Posting posting, Alert.Mode mode) {
        return new Alert(Ids.newId(), user.id(), posting.id(), 78, List.of("Java", "Spring Boot"),
                List.of("Kafka"), mode, Alert.Status.QUEUED, NOW, null, null, null, null);
    }

    private PostingTags tagsFor(Posting posting, int variant) {
        return new PostingTags(posting.id(),
                RoleCategory.values()[variant % RoleCategory.values().length],
                Seniority.values()[variant % Seniority.values().length],
                1.5, null, true,
                EmploymentType.values()[variant % EmploymentType.values().length],
                WorkMode.values()[variant % WorkMode.values().length],
                RemoteScope.values()[variant % RemoteScope.values().length],
                List.of("Bengaluru"), List.of("IN"), List.of("Java", "PostgreSQL"), "Backend role.",
                Tagger.values()[variant % Tagger.values().length], "gemini-3.5-flash-lite", NOW);
    }

    @Test
    void boardsAreUniquePerSourceAndToken() {
        Board board = newBoard();
        assertThat(boards.insertIfAbsent(Source.GREENHOUSE, board.token(), "ExampleCo again")).isFalse();
        assertThat(boards.insertIfAbsent(Source.LEVER, board.token(), "Same token, other platform")).isTrue();
        assertThat(board.enabled()).isTrue();
        assertThat(board.checkIntervalS()).isEqualTo(180);
        assertThat(boards.findEnabled()).extracting(Board::id).contains(board.id());
    }

    /** Issue #249: pooled connections prepare statements on the server on first use, so later runs skip the SQL. */
    @Test
    void pooledConnectionsPrepareStatementsOnFirstUse(@Autowired javax.sql.DataSource dataSource) throws Exception {
        try (var connection = dataSource.getConnection()) {
            assertThat(connection.unwrap(org.postgresql.PGConnection.class).getPrepareThreshold()).isEqualTo(1);
        }
        // the same statement twice on pooled connections: still answers after it's been prepared
        assertThat(jdbc.sql("select count(*) from boards where id = :id").param("id", -1L).query(Long.class).single())
                .isZero();
        assertThat(jdbc.sql("select count(*) from boards where id = :id").param("id", -2L).query(Long.class).single())
                .isZero();
    }

    /** Issue #247: seed loading compares its files with every stored board's key and domain. */
    @Test
    void storedBoardsCarryTheirKeyAndDomain() {
        Board board = newBoard();
        assertThat(boards.findAllStored()).contains(new BoardRepository.Stored(Source.GREENHOUSE, board.token(), null));
        assertThat(boards.updateDomain(Source.GREENHOUSE, board.token(), "example.com")).isTrue();
        assertThat(boards.findAllStored())
                .contains(new BoardRepository.Stored(Source.GREENHOUSE, board.token(), "example.com"));
    }

    private Posting queued(Board board, Instant firstSeen, String description) {
        var posting = new Posting(Ids.newId(), board.id(), board.source(), "ext-" + UUID.randomUUID(),
                "https://boards.example.com/jobs/3", "Backend Engineer", "ExampleCo", "Pune, India", List.of(), null,
                firstSeen, firstSeen, 0, null, "hash-" + UUID.randomUUID(), description, false, null, false);
        assertThat(postings.insertAll(List.of(posting))).hasSize(1);
        return posting;
    }

    private record Stored(boolean text, Integer packedBytes) {}

    private Stored stored(UUID posting) {
        return jdbc.sql("select description_text is not null as text, octet_length(description_z) as packed "
                        + "from postings where id = :id")
                .param("id", posting)
                .query((rs, row) -> new Stored(rs.getBoolean("text"), (Integer) rs.getObject("packed")))
                .single();
    }

    /**
     * Issue #253: a description goes to the database packed, comes back out of the tagging queue and the outbox as
     * text, and tagging clears it. A row an older instance wrote as text during a deploy is queued, read and
     * cleared the same way. Times far ahead keep other tests' rows out of the queue; no test queues later ones.
     */
    @Test
    void descriptionsAreStoredPackedAndQueuedLikeTextOnes() {
        Instant at = Instant.parse("2091-03-01T10:00:00Z");
        Board board = newBoard();
        String text = "We are looking for a backend engineer with 2+ years of Java and PostgreSQL. ".repeat(40);
        Posting packed = queued(board, at, text);
        Posting old = queued(board, at.plusSeconds(1), null);
        jdbc.sql("update postings set description_text = :d where id = :id")
                .param("d", "Written by an older instance.").param("id", old.id()).update();

        assertThat(stored(packed.id())).satisfies(s -> {
            assertThat(s.text()).isFalse();
            assertThat(s.packedBytes()).isPositive().isLessThan(text.length() / 4);
        });
        assertThat(postings.countUntagged(at)).isEqualTo(2);
        assertThat(postings.findUnpublished(at.plusSeconds(60), at, 10))
                .extracting(u -> u.posting().descriptionText())
                .containsExactly(text, "Written by an older instance.");

        List<Posting> claimed = postings.claimUntagged(10, at.plusSeconds(5), Duration.ofMinutes(5), at);
        assertThat(claimed).extracting(Posting::descriptionText)
                .containsExactlyInAnyOrder(text, "Written by an older instance.");
        assertThat(postings.findById(packed.id()).orElseThrow().descriptionText()).isEqualTo(text);

        postings.finishTagging(packed.id());
        postings.finishTagging(old.id());
        assertThat(stored(packed.id())).isEqualTo(new Stored(false, null));
        assertThat(stored(old.id())).isEqualTo(new Stored(false, null));
        assertThat(postings.countUntagged(at)).isZero();
    }

    /** Issue #253: catch-up stores what it fetched packed too, and only for a job that holds no description. */
    @Test
    void aCaughtUpDescriptionIsStoredPacked() {
        Instant at = Instant.parse("2089-03-01T10:00:00Z"); // before the queue test's rows
        Board board = newBoard();
        Posting posting = queued(board, at, null);

        assertThat(postings.fillCatchUpDescription(posting.id(), "Caught up. ".repeat(50), at)).isTrue();
        assertThat(postings.fillCatchUpDescription(posting.id(), "Again.", at)).isFalse();

        assertThat(stored(posting.id()).packedBytes()).isPositive();
        assertThat(postings.claimUntagged(10, at, Duration.ofMinutes(5), at))
                .singleElement().extracting(Posting::descriptionText).isEqualTo("Caught up. ".repeat(50));
        postings.finishTagging(posting.id()); // nothing left in the queue for other tests' drains
    }

    /** A packed description that can't be read leaves its job without one, and the queue keeps working. */
    @Test
    void anUnreadableDescriptionDoesntStopTheQueue() {
        Instant at = Instant.parse("2090-03-01T10:00:00Z"); // between the other queue tests' rows
        Board board = newBoard();
        Posting damaged = queued(board, at, "Fine for now.");
        Posting fine = queued(board, at.plusSeconds(1), "Still fine.");
        jdbc.sql("update postings set description_z = decode('01ff00', 'hex') where id = :id")
                .param("id", damaged.id()).update();

        List<Posting> claimed = postings.claimUntagged(10, at.plusSeconds(5), Duration.ofMinutes(5), at);

        assertThat(claimed).extracting(Posting::id, Posting::descriptionText)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple(damaged.id(), null),
                        org.assertj.core.groups.Tuple.tuple(fine.id(), "Still fine."));
        postings.finishTagging(damaged.id());
        postings.finishTagging(fine.id());
    }

    /** Issue #253: maintenance clears a stale description in either column. */
    @Test
    void staleDescriptionsAreClearedInEitherColumn(@Autowired MaintenanceRepository maintenance) {
        Instant at = Instant.parse("2001-02-03T04:05:06Z");
        Board board = newBoard();
        Posting packed = queued(board, at, "Never tagged.");
        Posting old = queued(board, at, null);
        jdbc.sql("update postings set description_text = 'Never tagged either.' where id = :id")
                .param("id", old.id()).update();

        assertThat(maintenance.clearStaleDescriptions(at.plusSeconds(1))).isGreaterThanOrEqualTo(2);

        assertThat(stored(packed.id())).isEqualTo(new Stored(false, null));
        assertThat(stored(old.id())).isEqualTo(new Stored(false, null));
    }

    /** Issue #253: a board's open postings' external ids, for the first check after a restart. */
    @Test
    void openExternalIdsLeaveOutClosedPostings() {
        Board board = newBoard();
        Posting open = posting(board, "Pune, India", NOW, true);
        posting(board, "Pune, India", NOW, true);
        postings.closeAllOpen(board.id(), NOW); // closes both
        postings.markListed(board.id(), List.of(open.externalId()), false, NOW, 2); // reopens one

        assertThat(postings.findOpenExternalIds(board.id())).containsExactly(open.externalId());
        assertThat(postings.findOpenExternalIds(newBoard().id())).isEmpty();
    }

    private record Row(String externalId, int missing, Instant closedAt, Instant lastSeen) {}

    /**
     * Seven postings, one of each state a compare meets: listed and fresh (A), listed and counting a miss (B), listed
     * and last seen over a day ago (C), listed but closed (D), left out (E), left out and counting a miss (F), and
     * closed and left out (G).
     */
    private Board boardOfEveryState(Instant seen, Instant closed) {
        Board board = newBoard();
        for (String id : List.of("A", "B", "C", "D", "E", "F", "G")) {
            assertThat(postings.insertIfAbsent(new Posting(Ids.newId(), board.id(), board.source(), id,
                    "https://boards.example.com/jobs/" + id, "Engineer " + id, "ExampleCo", "Pune, India", List.of(),
                    null, seen, seen, 0, null, "hash-" + UUID.randomUUID(), null, false, null, true))).isTrue();
        }
        jdbc.sql("update postings set missing_count = 1 where board_id = :b and external_id in ('B', 'F')")
                .param("b", board.id()).update();
        jdbc.sql("update postings set last_seen_at = :t where board_id = :b and external_id = 'C'")
                .param("t", Sql.ts(seen.minus(Duration.ofDays(2)))).param("b", board.id()).update();
        jdbc.sql("update postings set closed_at = :t where board_id = :b and external_id in ('D', 'G')")
                .param("t", Sql.ts(closed)).param("b", board.id()).update();
        return board;
    }

    private List<Row> rows(Board board) {
        return jdbc.sql("select external_id, missing_count, closed_at, last_seen_at from postings where board_id = :b "
                        + "order by external_id")
                .param("b", board.id())
                .query((rs, row) -> new Row(rs.getString("external_id"), rs.getInt("missing_count"),
                        Sql.instant(rs, "closed_at"), Sql.instant(rs, "last_seen_at")))
                .list();
    }

    /**
     * Issue #255: sending only what changed (E and F left, D is back) leaves every row exactly as sending the whole
     * list does, and reports the same misses.
     */
    @Test
    void sendingOnlyWhatChangedWritesWhatTheWholeListWrites() {
        Instant seen = NOW;
        Instant closed = NOW.minus(Duration.ofDays(3));
        Instant now = NOW.plus(Duration.ofHours(1));
        Board whole = boardOfEveryState(seen, closed);
        Board changes = boardOfEveryState(seen, closed);

        var byList = postings.markListed(whole.id(), List.of("A", "B", "C", "D"), true, now, 2);
        var byChanges = postings.markListedChanges(changes.id(), List.of("E", "F"), Set.of("D"), now, 2);

        assertThat(rows(changes)).isEqualTo(rows(whole)).containsExactly(
                new Row("A", 0, null, seen),
                new Row("B", 0, null, now),
                new Row("C", 0, null, now),
                new Row("D", 0, null, now),     // reopened
                new Row("E", 1, null, seen),    // one miss
                new Row("F", 2, now, seen),     // its second: closed
                new Row("G", 0, closed, seen)); // closed and still left out: untouched
        assertThat(byChanges.closed()).hasSize(1).hasSameSizeAs(byList.closed());
        assertThat(byChanges.stillOpen()).isEqualTo(byList.stillOpen()).isEqualTo(1);
    }

    /** Nothing changed: nothing is written but an old last_seen_at, and nothing counts a miss. */
    @Test
    void anUnchangedListSendsNothingAndWritesOnlyStaleRows() {
        Instant seen = NOW;
        Board board = boardOfEveryState(seen, NOW.minus(Duration.ofDays(3)));
        Instant now = NOW.plus(Duration.ofHours(1));

        var misses = postings.markListedChanges(board.id(), List.of(), List.of(), now, 2);

        assertThat(misses.closed()).isEmpty();
        assertThat(misses.settled()).isTrue();
        assertThat(rows(board)).extracting(Row::externalId, Row::missing, Row::lastSeen).containsExactly(
                org.assertj.core.groups.Tuple.tuple("A", 0, seen),
                org.assertj.core.groups.Tuple.tuple("B", 0, now), // listed again: its miss is forgiven
                org.assertj.core.groups.Tuple.tuple("C", 0, now),
                org.assertj.core.groups.Tuple.tuple("D", 0, seen), // closed, and not back: untouched
                org.assertj.core.groups.Tuple.tuple("E", 0, seen),
                org.assertj.core.groups.Tuple.tuple("F", 0, now),
                org.assertj.core.groups.Tuple.tuple("G", 0, seen));
    }

    /** Issue #10: seed loading sets the company's domain, and an alert's delivery carries it for the logo. */
    @Test
    void theCompanyDomainIsSetOnceAndReachesTheAlertsDelivery() {
        Board board = newBoard();
        Posting posting = newPosting(board);
        Alert alert = alert(newUser(), posting, Alert.Mode.INSTANT);
        assertThat(alerts.insertIfAbsent(alert)).isTrue();
        assertThat(alerts.findDelivery(alert.id()).orElseThrow().companyDomain()).isNull();

        assertThat(boards.updateDomain(Source.GREENHOUSE, board.token(), "example.com")).isTrue();
        assertThat(boards.updateDomain(Source.GREENHOUSE, board.token(), "example.com")).isFalse(); // unchanged
        assertThat(alerts.findDelivery(alert.id()).orElseThrow().companyDomain()).isEqualTo("example.com");

        // The column only takes a bare host name, because it ends up inside a logo URL.
        assertThatThrownBy(() -> boards.updateDomain(Source.GREENHOUSE, board.token(), "https://example.com/x"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    void postingsRoundTripAndTheSameJobCannotBeInsertedTwice() {
        Posting posting = newPosting(newBoard());
        assertThat(postings.findById(posting.id())).contains(posting);

        var sameJobNewId = new Posting(Ids.newId(), posting.boardId(), posting.source(), posting.externalId(),
                posting.url(), posting.title(), posting.company(), posting.locationRaw(), posting.departments(),
                null, NOW, NOW, 0, null, "hash-1", null, false, null, false);
        assertThat(postings.insertIfAbsent(sameJobNewId)).isFalse();
        assertThat(postings.findById(sameJobNewId.id())).isEmpty();
    }

    /**
     * Issue #190: a repost is the same fingerprint on a job still open, or closed within the window, however long ago
     * it was first seen. A job open for 45 days, closed and posted again under a new id is a repost.
     */
    @Test
    void aFingerprintCountsAsSeenWhileItsJobIsOpenOrRecentlyClosed() {
        Board board = newBoard();
        Instant since = NOW.minus(java.time.Duration.ofDays(30));
        String open = "hash-open-" + UUID.randomUUID();
        String closedLately = "hash-closed-lately-" + UUID.randomUUID();
        String closedLongAgo = "hash-closed-long-ago-" + UUID.randomUUID();
        insertSeen(board, open, NOW.minus(java.time.Duration.ofDays(45)), null);
        insertSeen(board, closedLately, NOW.minus(java.time.Duration.ofDays(60)), NOW.minus(java.time.Duration.ofDays(2)));
        insertSeen(board, closedLongAgo, NOW.minus(java.time.Duration.ofDays(90)), NOW.minus(java.time.Duration.ofDays(40)));

        assertThat(postings.findHashesSeenSince(List.of(open, closedLately, closedLongAgo, "hash-never"), since))
                .containsExactlyInAnyOrder(open, closedLately);
    }

    private void insertSeen(Board board, String hash, Instant firstSeen, Instant closedAt) {
        assertThat(postings.insertIfAbsent(new Posting(Ids.newId(), board.id(), board.source(), "ext-" + UUID.randomUUID(),
                "https://boards.example.com/jobs/2", "Backend Engineer I", "ExampleCo", "Bengaluru, India", List.of(),
                null, firstSeen, closedAt == null ? NOW : closedAt, 0, closedAt, hash, null, false, null, false)))
                .isTrue();
    }

    /** Issue #193: a stopped board's jobs close, and those it still lists reopen when it answers again. */
    @Test
    void aStoppedBoardsJobsCloseAndReopenIfStillListed() {
        Posting posting = newPosting(newBoard());
        Instant later = NOW.plusSeconds(3600);

        assertThat(postings.closeAllOpen(posting.boardId(), later)).containsExactly(posting.id());
        assertThat(postings.findById(posting.id()).orElseThrow().closedAt()).isEqualTo(later);
        assertThat(postings.closeAllOpen(posting.boardId(), later)).as("nothing open is left").isEmpty();

        postings.markListed(posting.boardId(), List.of(posting.externalId()), true, later.plusSeconds(60), 2);
        assertThat(postings.findById(posting.id()).orElseThrow().closedAt()).isNull();
    }

    @Test
    void tagsRoundTripAndAnUpsertReplacesThem() {
        Posting posting = newPosting(newBoard());
        tags.upsert(tagsFor(posting, 0));
        PostingTags retagged = tagsFor(posting, 1);
        tags.upsert(retagged);
        assertThat(tags.findByPostingId(posting.id())).contains(retagged);
    }

    @Test
    void everyJavaEnumValueSatisfiesTheDatabaseCheckConstraints() {
        Posting posting = newPosting(newBoard());
        // RoleCategory is the longest tag enum, so cycling through it with modulo covers every tag value.
        for (int v = 0; v < RoleCategory.values().length; v++) {
            tags.upsert(tagsFor(posting, v)); // throws if any value violates a CHECK constraint
        }
        for (Source source : Source.values()) {
            assertThat(boards.insertIfAbsent(source, "enum-" + UUID.randomUUID(), "EnumCo")).isTrue();
        }
        User user = newUser();
        for (User.Status status : User.Status.values()) {
            assertThat(users.updateStatus(user.id(), status)).isTrue();
        }
        for (Alert.Mode mode : Alert.Mode.values()) {
            assertThat(alerts.insertIfAbsent(alert(user, newPosting(newBoard()), mode))).isTrue();
        }
        for (String status : Sql.dbValues(Alert.Status.class)) {
            jdbc.sql("update alerts set status = :s where user_id = :u").param("s", status).param("u", user.id()).update();
        }
        for (String feedback : Sql.dbValues(Alert.Feedback.class)) {
            jdbc.sql("update alerts set feedback = :f where user_id = :u").param("f", feedback).param("u", user.id())
                    .update();
        }
        long tick = ticks.start(NOW);
        for (TickRepository.Status status : TickRepository.Status.values()) {
            ticks.finish(tick, NOW, 0, 0, 0, 0, status);
        }
    }

    /**
     * Issue #203: only queued instant alerts are claimed; a claim can be given back; and an instant alert left
     * 'sending' by a dead process goes back to 'queued' once its claim is old, while a recent claim is left alone.
     */
    @Test
    void claimsAreInstantOnlyCanBeGivenBackAndStuckOnesAreRequeued() {
        User user = newUser();
        Alert instant = alert(user, newPosting(newBoard()), Alert.Mode.INSTANT);
        Alert digest = alert(user, newPosting(newBoard()), Alert.Mode.DIGEST);
        Alert recent = alert(user, newPosting(newBoard()), Alert.Mode.INSTANT);
        alerts.insertIfAbsent(instant);
        alerts.insertIfAbsent(digest);
        alerts.insertIfAbsent(recent);

        assertThat(alerts.claimForSending(digest.id(), NOW)).isFalse();
        assertThat(alerts.claimForSending(instant.id(), NOW)).isTrue();
        assertThat(alerts.claimForSending(instant.id(), NOW)).as("claimed once").isFalse();
        alerts.releaseClaim(instant.id());
        assertThat(alerts.findById(instant.id()).orElseThrow().status()).isEqualTo(Alert.Status.QUEUED);

        assertThat(alerts.claimForSending(instant.id(), NOW.minus(Duration.ofMinutes(30)))).isTrue();
        assertThat(alerts.claimForSending(recent.id(), NOW.minus(Duration.ofMinutes(1)))).isTrue();
        assertThat(alerts.requeueStuckSending(NOW.minus(Duration.ofMinutes(10)))).isGreaterThanOrEqualTo(1);
        assertThat(alerts.findById(instant.id()).orElseThrow().status()).isEqualTo(Alert.Status.QUEUED);
        assertThat(alerts.findById(recent.id()).orElseThrow().status()).isEqualTo(Alert.Status.SENDING);
    }

    @Test
    void theDatabaseRejectsASecondAlertForTheSameUserAndPosting() {
        User user = newUser();
        Posting posting = newPosting(newBoard());
        Alert first = alert(user, posting, Alert.Mode.INSTANT);

        assertThat(alerts.insertIfAbsent(first)).isTrue();
        assertThat(alerts.insertIfAbsent(alert(user, posting, Alert.Mode.DIGEST))).isFalse();
        // Even SQL that skips the repository's "on conflict" is refused by the unique constraint.
        assertThatThrownBy(() -> jdbc.sql("""
                        insert into alerts (id, user_id, posting_id, score, mode)
                        values (:id, :user, :posting, 90, 'instant')
                        """)
                .param("id", Ids.newId()).param("user", user.id()).param("posting", posting.id())
                .update())
                .isInstanceOf(DuplicateKeyException.class);

        assertThat(alerts.findById(first.id())).contains(first);
        assertThat(jdbc.sql("select count(*) from alerts where user_id = :u").param("u", user.id())
                .query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void usersAreUniquePerTelegramAccount() {
        User user = newUser();
        assertThat(users.findByTelegramUserId(user.telegramUserId())).contains(user);
        assertThat(user.status()).isEqualTo(User.Status.ONBOARDING);
        assertThatThrownBy(() -> users.create(user.telegramUserId(), 1, "Dup", null, NOW))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void profilesRoundTrip() {
        User user = newUser();
        var profile = new Profile(user.id(), List.of(RoleCategory.BACKEND, RoleCategory.FULLSTACK),
                List.of("Bengaluru", "Pune"), true, false, 1.5, true, List.of("Java", "Spring Boot", "PostgreSQL"),
                List.of(RoleCategory.BACKEND), 2026, 60, 8, "ab".repeat(32), NOW, NOW);
        profiles.upsert(profile);
        assertThat(profiles.findByUserId(user.id())).contains(profile);
    }

    @Test
    void botSessionsStoreJson() {
        User user = newUser();
        sessions.save(user.id(), "onboarding.roles", "{\"roles\": [\"backend\"]}", NOW);
        BotSession session = sessions.find(user.id()).orElseThrow();
        assertThat(session.state()).isEqualTo("onboarding.roles");
        assertThat(session.dataJson()).isEqualTo("{\"roles\": [\"backend\"]}");
        assertThat(sessions.delete(user.id())).isTrue();
    }

    @Test
    void deletingAUserErasesTheirProfileSessionAndAlerts() {
        User user = newUser();
        profiles.upsert(new Profile(user.id(), List.of(RoleCategory.BACKEND), List.of(), false, false, 0, false,
                List.of(), List.of(), null, 55, 10, null, null, NOW));
        sessions.save(user.id(), "idle", "{}", NOW);
        Alert alert = alert(user, newPosting(newBoard()), Alert.Mode.INSTANT);
        alerts.insertIfAbsent(alert);

        assertThat(users.delete(user.id())).isTrue();

        assertThat(users.findById(user.id())).isEmpty();
        assertThat(profiles.findByUserId(user.id())).isEmpty();
        assertThat(sessions.find(user.id())).isEmpty();
        assertThat(alerts.findById(alert.id())).isEmpty();
    }

    @Test
    void consumersAndWebhooksAreIdempotent() {
        UUID eventId = Ids.newId();
        assertThat(processedEvents.markProcessed(eventId, "eb-matcher")).isTrue();
        assertThat(processedEvents.markProcessed(eventId, "eb-matcher")).isFalse();
        assertThat(processedEvents.markProcessed(eventId, "eb-notifier")).isTrue(); // per consumer

        long updateId = TELEGRAM_IDS.incrementAndGet();
        assertThat(telegramUpdates.markReceived(updateId)).isTrue();
        assertThat(telegramUpdates.markReceived(updateId)).isFalse();
    }

    @Test
    void ticksRecordTheirOutcome() {
        long id = ticks.start(NOW);
        assertThat(ticks.findById(id).orElseThrow().status()).isEqualTo(TickRepository.Status.RUNNING);

        Instant finished = NOW.plusSeconds(12);
        ticks.finish(id, finished, 120, 2, 7, 3, TickRepository.Status.PARTIAL);

        assertThat(ticks.findById(id)).contains(
                new TickRepository.Tick(id, NOW, finished, 120, 2, 7, 3, TickRepository.Status.PARTIAL));
    }

    @Autowired GeminiUsageRepository geminiUsage;
    @Autowired MaintenanceRepository maintenance;
    @Autowired OpsStatsRepository opsStats;

    /** Issue #145: the nightly job reads the database's size to keep it under the free plan's 500 MB. */
    @Test
    void theDatabaseKnowsItsSize() {
        assertThat(maintenance.databaseBytes()).isBetween(1L, 500L * 1024 * 1024);
    }

    @Test
    void theGeminiCounterStopsAtTheCapAtomically() {
        java.time.LocalDate day = java.time.LocalDate.of(2001, 1, (int) (TELEGRAM_IDS.incrementAndGet() % 28) + 1);
        jdbc.sql("delete from gemini_usage where day = :d").param("d", day).update();

        assertThat(geminiUsage.tryIncrement(day, 2)).hasValue(1);
        assertThat(geminiUsage.tryIncrement(day, 2)).hasValue(2);
        assertThat(geminiUsage.tryIncrement(day, 2)).isEmpty();
        assertThat(geminiUsage.used(day)).isEqualTo(2);
        assertThat(geminiUsage.tryIncrement(day, 0)).isEmpty();
    }

    @Test
    void activationRecordsConsentOnlyOnce() {
        User user = newUser();
        users.activate(user.id(), NOW);
        users.activate(user.id(), NOW.plusSeconds(3600));

        User active = users.findById(user.id()).orElseThrow();
        assertThat(active.status()).isEqualTo(User.Status.ACTIVE);
        assertThat(active.consentAt()).isEqualTo(NOW);
    }

    /** Sent alerts only: a skipped, cancelled, failed or queued alert never reached the user. */
    @Test
    void userStatsCountSentAlertsFeedbackAndTheMostMissingSkill() {
        User user = newUser();
        Board board = newBoard();
        for (int i = 0; i < 3; i++) {
            Alert a = new Alert(Ids.newId(), user.id(), newPosting(board).id(), 70, List.of("Java"),
                    i < 2 ? List.of("Kafka", "Docker") : List.of("Docker"), i == 0 ? Alert.Mode.DIGEST : Alert.Mode.INSTANT,
                    Alert.Status.SENT, NOW, NOW, null, i == 0 ? Alert.Feedback.NOT_RELEVANT : Alert.Feedback.RELEVANT, NOW);
            alerts.insertIfAbsent(a);
        }
        // Counted, these would make 8 alerts, 7 instant, and Rust the most-missed skill.
        for (Alert.Status unsent : List.of(Alert.Status.QUEUED, Alert.Status.SENDING, Alert.Status.FAILED,
                Alert.Status.SKIPPED, Alert.Status.CANCELLED)) {
            alerts.insertIfAbsent(new Alert(Ids.newId(), user.id(), newPosting(board).id(), 70, List.of("Java"),
                    List.of("Rust"), Alert.Mode.INSTANT, unsent, NOW, null, null, null, null));
        }

        AlertRepository.UserStats stats = alerts.statsForUser(user.id(), NOW.minusSeconds(60));

        assertThat(stats).isEqualTo(new AlertRepository.UserStats(3, 2, 1, 2, 1, "Docker"));
        assertThat(alerts.statsForUser(user.id(), NOW.plusSeconds(60)).total()).isZero();
    }

    @Test
    void opsStatsAnswer() {
        newPosting(newBoard());
        ticks.start(NOW);

        assertThat(opsStats.latestTick()).isPresent();
        assertThat(opsStats.boardHealth().enabled()).isPositive();
        assertThat(opsStats.newPostingsSince(NOW.minusSeconds(1))).isPositive();
        assertThat(opsStats.alertsSince(Instant.EPOCH)).isNotNegative();
    }

    /** Spec section 8: a failing board backs off (3, 6, 12… minutes, at most an hour) and is disabled at 20. */
    @Test
    void aFailingBoardBacksOffThenIsDisabled() {
        Board board = newBoard();
        Instant now = Instant.parse("2026-11-27T08:00:00Z");
        boards.recordSuccess(board.id(), now.minusSeconds(86_400), 12, "W/\"1\"");
        long[] expectedWaits = {180, 360, 720, 1440, 2880, 3600, 3600};
        for (long wait : expectedWaits) {
            assertThat(boards.recordFailure(board.id(), now, "HTTP 503")).isFalse();
            Board b = boards.findById(board.id()).orElseThrow();
            assertThat(java.time.Duration.between(now, b.nextCheckAt()).toSeconds()).isEqualTo(wait);
        }
        assertThat(boards.findDue(now)).extracting(Board::id).doesNotContain(board.id());
        assertThat(boards.findDue(now.plusSeconds(3600))).extracting(Board::id).contains(board.id());

        for (int i = expectedWaits.length + 1; i < BoardRepository.DISABLE_AFTER_FAILURES; i++) {
            assertThat(boards.recordFailure(board.id(), now, "HTTP 503")).isFalse();
        }
        assertThat(boards.recordFailure(board.id(), now, "HTTP 503")).as("the 20th failure").isTrue();
        assertThat(boards.findById(board.id()).orElseThrow().enabled()).isFalse();
        assertThat(boards.findDue(now.plusSeconds(86_400))).extracting(Board::id).doesNotContain(board.id());
        assertThat(boards.findDisabled()).extracting(Board::id).contains(board.id());

        boards.reEnable(board.id(), now);
        Board back = boards.findById(board.id()).orElseThrow();
        assertThat(back.enabled()).isTrue();
        assertThat(back.consecutiveFailures()).isZero();
        assertThat(boards.findDue(now)).extracting(Board::id).contains(board.id());
        // Issue #190: its next check is a baseline, so the jobs posted while it was off don't go out as new.
        assertThat(back.lastSuccessAt()).isNull();
        assertThat(back.etag()).isNull();
    }

    /**
     * Issue #226: 429s back a board off like any failure but never turn it off; their count stops one short, so the
     * board's next other failure still does.
     */
    @Test
    void rateLimitedChecksBackOffButNeverTurnABoardOff() {
        Board board = newBoard();
        Instant now = Instant.parse("2026-11-27T08:00:00Z");
        boards.recordSuccess(board.id(), now.minusSeconds(86_400), 12, "full:2026-11-26");
        long[] expectedWaits = {180, 360, 720, 1440, 2880, 3600, 3600};
        for (long wait : expectedWaits) {
            boards.recordRateLimited(board.id(), now, "429 Too Many Requests");
            Board b = boards.findById(board.id()).orElseThrow();
            assertThat(java.time.Duration.between(now, b.nextCheckAt()).toSeconds()).isEqualTo(wait);
        }
        for (int i = expectedWaits.length; i < BoardRepository.DISABLE_AFTER_FAILURES + 5; i++) {
            boards.recordRateLimited(board.id(), now, "429 Too Many Requests");
        }

        Board limited = boards.findById(board.id()).orElseThrow();
        assertThat(limited.enabled()).isTrue();
        assertThat(limited.consecutiveFailures()).isEqualTo(BoardRepository.DISABLE_AFTER_FAILURES - 1);
        assertThat(limited.lastError()).isEqualTo("429 Too Many Requests");
        assertThat(limited.etag()).as("its full-list day is kept").isEqualTo("full:2026-11-26");
        assertThat(boards.findDue(now.plusSeconds(3600))).extracting(Board::id).contains(board.id());

        assertThat(boards.recordFailure(board.id(), now, "404 Not Found")).as("the next other failure").isTrue();
    }

    /** Issue #124: a board its source didn't ask, during a pause after a 429, waits for the pause and nothing else. */
    @Test
    void aDeferredBoardIsDueWhenThePauseEndsAndKeepsItsFailureCount() {
        Board board = newBoard();
        Instant now = Instant.parse("2026-11-27T08:00:00Z");
        boards.recordFailure(board.id(), now, "429 Too Many Requests");
        Board failedOnce = boards.findById(board.id()).orElseThrow();

        boards.recordDeferred(board.id(), now.plusSeconds(90));

        Board deferred = boards.findById(board.id()).orElseThrow();
        assertThat(deferred.nextCheckAt()).isEqualTo(now.plusSeconds(90));
        assertThat(deferred.consecutiveFailures()).isEqualTo(1);
        assertThat(deferred.lastError()).isEqualTo("429 Too Many Requests");
        assertThat(deferred.lastCheckedAt()).isEqualTo(failedOnce.lastCheckedAt());
        assertThat(deferred.enabled()).isTrue();
    }

    /**
     * Issue #222: one statement writes a tick's answered checks, as {@code recordSuccess} and {@code recordNotModified}
     * would one by one, and one more its deferrals.
     */
    @Test
    void answeredAndDeferredBoardsAreWrittenInOneStatementEach() {
        Board listedBoard = newBoard();
        Board unmodifiedBoard = newBoard();
        Board deferredBoard = newBoard();
        Instant before = Instant.parse("2026-11-27T08:00:00Z");
        boards.recordFailure(listedBoard.id(), before, "HTTP 503");
        boards.recordSuccess(unmodifiedBoard.id(), before, 7, "W/\"old\"");
        Instant at = Instant.parse("2026-11-27T09:00:00.123456Z");

        boards.recordAnswered(List.of(BoardRepository.Answered.listed(listedBoard.id(), at, 12, "full:2026-11-27"),
                BoardRepository.Answered.notModified(unmodifiedBoard.id(), at.plusSeconds(1))));
        boards.recordDeferred(Map.of(deferredBoard.id(), at.plusSeconds(90)));

        Board listed = boards.findById(listedBoard.id()).orElseThrow();
        assertThat(listed.lastCheckedAt()).isEqualTo(at);
        assertThat(listed.lastSuccessAt()).isEqualTo(at);
        assertThat(listed.consecutiveFailures()).isZero();
        assertThat(listed.lastError()).isNull();
        assertThat(listed.lastJobCount()).isEqualTo(12);
        assertThat(listed.etag()).isEqualTo("full:2026-11-27");
        assertThat(listed.nextCheckAt()).isEqualTo(at.plusSeconds(listed.checkIntervalS()));
        Board unmodified = boards.findById(unmodifiedBoard.id()).orElseThrow();
        assertThat(unmodified.lastCheckedAt()).isEqualTo(at.plusSeconds(1));
        assertThat(unmodified.lastSuccessAt()).isEqualTo(at.plusSeconds(1));
        assertThat(unmodified.lastJobCount()).as("a 304 keeps the count").isEqualTo(7);
        assertThat(unmodified.etag()).as("and the ETag").isEqualTo("W/\"old\"");
        Board deferred = boards.findById(deferredBoard.id()).orElseThrow();
        assertThat(deferred.nextCheckAt()).isEqualTo(at.plusSeconds(90));
        assertThat(deferred.lastCheckedAt()).isNull();

        boards.recordAnswered(List.of()); // nothing to write, nothing sent
        boards.recordDeferred(Map.of());
    }

    /** A board checked at :05 is due again at the next tick at :00, not the one after. */
    @Test
    void aBoardIsDueUpTo30SecondsEarly() {
        Board board = newBoard();
        Instant checked = Instant.parse("2026-11-27T10:00:05Z");
        boards.recordNotModified(board.id(), checked); // next check at 10:03:05
        assertThat(boards.findDue(Instant.parse("2026-11-27T10:03:00Z"))).extracting(Board::id).contains(board.id());
        assertThat(boards.findDue(Instant.parse("2026-11-27T10:02:00Z"))).extracting(Board::id).doesNotContain(board.id());
    }

    private Posting posting(Board board, String location, Instant firstSeen, boolean baseline) {
        var posting = new Posting(Ids.newId(), board.id(), board.source(), "ext-" + UUID.randomUUID(),
                "https://boards.example.com/jobs/2", "Backend Engineer", "ExampleCo", location, List.of(), null,
                firstSeen, firstSeen, 0, null, "hash-" + UUID.randomUUID(), null, false, null, baseline);
        assertThat(postings.insertIfAbsent(posting)).isTrue();
        return posting;
    }

    /** Issue #24: Postgres reads the India pattern as whole words, so Indiana and Indianapolis aren't India. */
    @Test
    void indiaLocationsMatchWholeWordsInPostgres() {
        Instant now = Instant.now();
        Board board = newBoard();
        // Issue #33: Lucknow comes from Cities.names(), the longer pattern Postgres now runs; Thanet isn't Thane.
        List<UUID> india = Stream.of("Bengaluru, India", "Remote - India", "Pune", "India (Remote)",
                        "Lucknow, Uttar Pradesh")
                .map(location -> posting(board, location, now, true).id()).toList();
        List<UUID> elsewhere = Stream.of("Indianapolis, IN", "Indiana, United States", "Remote - US", "Thanet, Kent")
                .map(location -> posting(board, location, now, true).id()).toList();

        var candidates = postings.catchUpCandidates(CatchUp.INDIA_LOCATION, now.minus(Duration.ofDays(30)),
                Integer.MAX_VALUE);
        var found = candidates.stream().map(PostingRepository.CatchUpCandidate::postingId).toList();

        assertThat(found).containsAll(india).doesNotContainAnyElementsOf(elsewhere);
        // Issue #241: with what the board listed, for platforms that describe a job from its link.
        assertThat(candidates).filteredOn(c -> c.postingId().equals(india.getLast())).singleElement()
                .satisfies(c -> {
                    assertThat(c.title()).isEqualTo("Backend Engineer");
                    assertThat(c.url()).isEqualTo("https://boards.example.com/jobs/2");
                    assertThat(c.locationRaw()).isEqualTo("Lucknow, Uttar Pradesh");
                });
    }

    /**
     * Issue #243: a board is worth the tech jobs in India or remote it posted in the window, open or closed since:
     * not a first check's baseline, not a repost, tagged with a tech role or not tagged yet. Issue #100: a sales job
     * doesn't count.
     */
    @Test
    void aBoardIsWorthTheWantedJobsItPostedInTheWindow() {
        Instant now = Instant.now();
        Board busy = newBoard();
        Board baselineOnly = newBoard();
        Board abroad = newBoard();
        Board old = newBoard();
        Board empty = newBoard();
        Board sales = newBoard();
        Board reposted = newBoard();
        posting(busy, "Bengaluru, India", now.minus(Duration.ofDays(1)), false); // not tagged yet
        tags.upsert(tagged(posting(busy, "Pune, India", now, false), RoleCategory.BACKEND, Seniority.SENIOR, false));
        Posting closed = posting(busy, "Remote", now.minus(Duration.ofDays(20)), false);
        jdbc.sql("update postings set closed_at = now() where id = :id").param("id", closed.id()).update();
        posting(baselineOnly, "Pune, India", now, true);
        posting(abroad, "Austin, TX", now, false);
        posting(old, "Remote", now.minus(Duration.ofDays(31)), false);
        tags.upsert(tagged(posting(sales, "Mumbai, India", now, false), RoleCategory.OTHER, Seniority.MID, false));
        Posting repost = posting(reposted, "Pune, India", now, false);
        jdbc.sql("update postings set is_repost = true where id = :id").param("id", repost.id()).update();

        Map<Long, BoardRepository.BoardValue> values = values(now);

        assertThat(values.get(busy.id())).satisfies(v -> {
            assertThat(v.relevant()).isEqualTo(3);
            assertThat(v.fresher()).isZero();
            assertThat(v.openFresher()).isFalse();
            assertThat(v.source()).isEqualTo(Source.GREENHOUSE);
            assertThat(v.checkIntervalS()).isEqualTo(busy.checkIntervalS());
            assertThat(v.createdAt()).isEqualTo(busy.createdAt());
        });
        assertThat(List.of(baselineOnly, abroad, old, empty, sales, reposted))
                .allSatisfy(b -> assertThat(values.get(b.id()).relevant()).as(b.token()).isZero());
    }

    /**
     * Issue #243: of those jobs, the entry-level ones (fresher-friendly, internships, or junior, new-grad or intern
     * level) are counted again. Issue #100: a board with such a tech job in India or remote open now, even one from
     * its first check, is marked.
     */
    @Test
    void entryLevelJobsAreCountedAgainAndAnOpenOneMarksTheBoard() {
        Instant now = Instant.now();
        Board openBaseline = newBoard();
        Board closedNewGrad = newBoard();
        Board seniorOnly = newBoard();
        Board juniorSales = newBoard();
        Board juniorAbroad = newBoard();
        Board intern = newBoard();
        tags.upsert(tagged(posting(openBaseline, "Bengaluru, India", now.minus(Duration.ofDays(60)), true),
                RoleCategory.BACKEND, Seniority.UNKNOWN, true));
        Posting newGrad = posting(closedNewGrad, "Remote - India", now.minus(Duration.ofDays(10)), false);
        tags.upsert(tagged(newGrad, RoleCategory.FRONTEND, Seniority.NEW_GRAD, false));
        jdbc.sql("update postings set closed_at = now() where id = :id").param("id", newGrad.id()).update();
        tags.upsert(tagged(posting(seniorOnly, "Pune, India", now, false), RoleCategory.BACKEND, Seniority.SENIOR, false));
        tags.upsert(tagged(posting(juniorSales, "Pune, India", now, false), RoleCategory.OTHER, Seniority.JUNIOR, true));
        tags.upsert(tagged(posting(juniorAbroad, "Austin, TX", now, false), RoleCategory.BACKEND, Seniority.JUNIOR, true));
        tags.upsert(tagged(posting(intern, "Pune, India", now, false), RoleCategory.BACKEND, Seniority.UNKNOWN, false,
                EmploymentType.INTERNSHIP));

        Map<Long, BoardRepository.BoardValue> values = values(now);

        assertThat(worth(values, openBaseline)).containsExactly(0, 0, true);
        assertThat(worth(values, closedNewGrad)).containsExactly(1, 1, false);
        assertThat(worth(values, seniorOnly)).containsExactly(1, 0, false);
        assertThat(worth(values, juniorSales)).containsExactly(0, 0, false);
        assertThat(worth(values, juniorAbroad)).containsExactly(0, 0, false);
        assertThat(worth(values, intern)).containsExactly(1, 1, true);
    }

    private Map<Long, BoardRepository.BoardValue> values(Instant now) {
        return boards.values(now.minus(Duration.ofDays(30)), "(india|pune|bengaluru|remote)")
                .stream().collect(Collectors.toMap(BoardRepository.BoardValue::id, v -> v));
    }

    private static List<Object> worth(Map<Long, BoardRepository.BoardValue> values, Board board) {
        BoardRepository.BoardValue v = values.get(board.id());
        return List.of(v.relevant(), v.fresher(), v.openFresher());
    }

    private PostingTags tagged(Posting posting, RoleCategory role, Seniority seniority, boolean fresherFriendly) {
        return tagged(posting, role, seniority, fresherFriendly, EmploymentType.FULL_TIME);
    }

    private PostingTags tagged(Posting posting, RoleCategory role, Seniority seniority, boolean fresherFriendly,
            EmploymentType type) {
        return new PostingTags(posting.id(), role, seniority, null, null, fresherFriendly, type,
                WorkMode.HYBRID, RemoteScope.UNKNOWN, List.of(), List.of("IN"), List.of("Java"), "A role.",
                Tagger.FALLBACK, null, NOW);
    }

    /**
     * Issue #243: a month's bytes add up across calls (and restarts); a check budget is kept until a new one is
     * stored, and the last one stored is found from a later month that has none yet.
     */
    @Test
    void aMonthsBytesAddUpAndTheLastCheckBudgetIsKept() {
        LocalDate march = LocalDate.parse("2031-03-01"); // far from any month the poller writes
        LocalDate april = march.plusMonths(1);
        try {
            assertThat(egress.add(march.plusDays(16), 1_000, 640.5, NOW))
                    .isEqualTo(new EgressRepository.Month(march, 1_000, 640.5));
            assertThat(egress.add(march, 2_500, null, NOW)).isEqualTo(new EgressRepository.Month(march, 3_500, 640.5));
            assertThat(egress.add(march, -7, 700.0, NOW)).as("never less").extracting(EgressRepository.Month::sentBytes)
                    .isEqualTo(3_500L);
            assertThat(egress.add(april, 10, null, NOW)).isEqualTo(new EgressRepository.Month(april, 10, null));

            assertThat(egress.lastCheckBudgetKb()).contains(700.0);
        } finally {
            jdbc.sql("delete from egress_months where month in (:months)").param("months", List.of(march, april))
                    .update();
        }
    }

    /** Issue #18: a board that just turned hot is checked sooner; a failing one keeps its backoff. */
    @Test
    void aShorterIntervalBringsTheNextCheckForwardUnlessTheBoardIsFailing() {
        Board quiet = newBoard();
        Board failing = newBoard();
        Instant checked = Instant.parse("2026-11-29T08:00:00Z");
        assertThat(boards.setIntervals(Map.of(quiet.id(), 1200, failing.id(), 1200), checked)).isEqualTo(2);
        boards.recordNotModified(quiet.id(), checked); // next check 08:20
        boards.recordFailure(failing.id(), checked, "HTTP 503"); // backs off one interval: 08:20

        assertThat(boards.setIntervals(Map.of(quiet.id(), 180, failing.id(), 180), checked.plusSeconds(60))).isEqualTo(2);

        Board q = boards.findById(quiet.id()).orElseThrow();
        assertThat(q.checkIntervalS()).isEqualTo(180);
        assertThat(q.nextCheckAt()).isEqualTo(checked.plusSeconds(180));
        Board f = boards.findById(failing.id()).orElseThrow();
        assertThat(f.checkIntervalS()).isEqualTo(180);
        assertThat(f.nextCheckAt()).as("backoff kept").isEqualTo(checked.plusSeconds(1200));

        // Longer again: the next check stays where it is; the next successful check uses the new interval.
        assertThat(boards.setIntervals(Map.of(quiet.id(), 600), checked.plusSeconds(120))).isEqualTo(1);
        assertThat(boards.findById(quiet.id()).orElseThrow().nextCheckAt()).isEqualTo(checked.plusSeconds(180));
        assertThat(boards.setIntervals(Map.of(quiet.id(), 600), checked.plusSeconds(180))).as("unchanged").isZero();

        boards.setIntervals(Map.of(quiet.id(), 180), checked); // back to the default the other tests' ticks expect
    }

    /** Issue #28: newly discovered boards take only a few places in a tick; boards already watched keep theirs. */
    @Test
    void aTickTakesOnlyAFewBoardsThatWereNeverChecked() {
        Board watched = newBoard();
        boards.recordNotModified(watched.id(), Instant.parse("2000-01-01T00:00:00Z"));
        for (int i = 0; i < 3; i++) {
            newBoard(); // never checked, so due at once
        }

        List<Board> due = boards.findDue(Instant.now(), 300, 2);

        assertThat(due).extracting(Board::id).contains(watched.id());
        assertThat(due).filteredOn(b -> b.lastSuccessAt() == null).hasSize(2);
        assertThat(boards.findDue(Instant.now(), 300, 300)).filteredOn(b -> b.lastSuccessAt() == null)
                .hasSizeGreaterThanOrEqualTo(3);
    }

    /**
     * Issue #155: a Workday first check is up to ~100 calls at one a second, so a tick takes on at most one
     * never-checked Workday board; other sources' never-checked boards keep their places.
     */
    @Test
    void aTickTakesAtMostOneNeverCheckedWorkdayBoard() {
        List<Long> mine = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            mine.add(newWorkdayBoard("acme" + i));
        }
        Board greenhouse = newBoard();
        mine.add(greenhouse.id());
        try {
            List<Board> firsts = boards.findDue(Instant.now(), 300, 300).stream()
                    .filter(b -> b.lastSuccessAt() == null).toList();

            assertThat(firsts).filteredOn(b -> b.source() == Source.WORKDAY)
                    .hasSize(BoardRepository.WORKDAY_FIRST_CHECKS_PER_TICK);
            assertThat(firsts).extracting(Board::id).contains(greenhouse.id());
        } finally {
            // Other ITs run ticks against this database; these boards point nowhere.
            jdbc.sql("update boards set enabled = false where id in (:ids)").param("ids", mine).update();
        }
    }

    /**
     * Issue #167: the tick's Workday first-check turn goes to the newest never-checked Workday board, so a company
     * added on its own doesn't wait behind a batch added before it.
     */
    @Test
    void theNewestNeverCheckedWorkdayBoardGoesFirst() {
        long batch = newWorkdayBoard("batch");
        long alone = newWorkdayBoard("alone");
        List<Long> mine = List.of(batch, alone);
        jdbc.sql("update boards set created_at = now() - interval '1 day' where id = :id").param("id", batch).update();
        try {
            List<Board> workday = boards.findDue(Instant.now(), 300, 300).stream()
                    .filter(b -> b.lastSuccessAt() == null && b.source() == Source.WORKDAY).toList();

            assertThat(workday).extracting(Board::id).containsExactly(alone);
        } finally {
            jdbc.sql("update boards set enabled = false where id in (:ids)").param("ids", mine).update();
        }
    }

    /**
     * Issue #172: a tick starts its checks in list order, so the never-checked boards come first: the Workday first
     * check then gets Workday's first call of the tick, before the regular checks can draw a 429.
     */
    @Test
    void neverCheckedBoardsComeFirstInATick() {
        Board watched = newBoard();
        boards.recordNotModified(watched.id(), Instant.parse("2000-01-01T00:00:00Z"));
        long fresh = newWorkdayBoard("first");
        try {
            List<Board> due = boards.findDue(Instant.now(), 300, 300);
            int lastNew = -1;
            int firstWatched = due.size();
            for (int i = 0; i < due.size(); i++) {
                if (due.get(i).lastSuccessAt() == null) {
                    lastNew = i;
                } else {
                    firstWatched = Math.min(firstWatched, i);
                }
            }

            assertThat(due).extracting(Board::id).contains(watched.id(), fresh);
            assertThat(lastNew).as("every never-checked board before the first watched one").isLessThan(firstWatched);
        } finally {
            jdbc.sql("update boards set enabled = false where id in (:ids)").param("ids", List.of(fresh)).update();
        }
    }

    /**
     * Issue #176: a check writes only the listed jobs that change: a missed one is reset, a closed one reopens, and
     * last_seen_at is refreshed only when it's over a day old. Every other listed job is left alone. A partial list
     * counts no misses.
     */
    @Test
    void aListWritesOnlyTheListedJobsThatChange() {
        Board board = newBoard();
        Posting fresh = newPosting(board);
        Posting missed = newPosting(board);
        Posting closed = newPosting(board);
        Posting stale = newPosting(board);
        jdbc.sql("update postings set missing_count = 2 where id = :id").param("id", missed.id()).update();
        jdbc.sql("update postings set missing_count = 3, closed_at = :t where id = :id")
                .param("t", Sql.ts(NOW)).param("id", closed.id()).update();
        jdbc.sql("update postings set last_seen_at = :t where id = :id")
                .param("t", Sql.ts(NOW.minus(Duration.ofDays(2)))).param("id", stale.id()).update();
        Instant later = NOW.plus(Duration.ofHours(1));

        Posting unlisted = newPosting(board);

        PostingRepository.Misses misses = postings.markListed(board.id(), List.of(fresh.externalId(),
                missed.externalId(), closed.externalId(), stale.externalId()), false, later, 2);

        assertThat(misses).isEqualTo(PostingRepository.Misses.NONE);
        assertThat(postings.findById(unlisted.id()).orElseThrow().missingCount()).as("partial list").isZero();
        assertThat(postings.findById(fresh.id()).orElseThrow().lastSeenAt()).as("seen an hour ago: left alone")
                .isEqualTo(NOW);
        assertThat(postings.findById(missed.id()).orElseThrow().missingCount()).isZero();
        Posting reopened = postings.findById(closed.id()).orElseThrow();
        assertThat(reopened.closedAt()).isNull();
        assertThat(reopened.missingCount()).isZero();
        assertThat(postings.findById(stale.id()).orElseThrow().lastSeenAt()).isEqualTo(later);
    }

    /**
     * Issue #243: a whole list gives each open job it leaves out one more miss and closes it at the second; jobs it
     * lists, and jobs already closed, are left out of the count.
     */
    @Test
    void aWholeListCountsAMissForEachOpenJobItLeavesOut() {
        Board board = newBoard();
        Posting listed = newPosting(board);
        Posting leftOutOnce = newPosting(board);
        Posting leftOutTwice = newPosting(board);
        Posting alreadyClosed = newPosting(board);
        jdbc.sql("update postings set missing_count = 1 where id = :id").param("id", leftOutTwice.id()).update();
        jdbc.sql("update postings set missing_count = 2, closed_at = :t where id = :id")
                .param("t", Sql.ts(NOW)).param("id", alreadyClosed.id()).update();
        Instant later = NOW.plus(Duration.ofHours(1));

        PostingRepository.Misses misses = postings.markListed(board.id(), List.of(listed.externalId()), true, later, 2);

        assertThat(misses.closed()).containsExactly(leftOutTwice.id());
        assertThat(misses.stillOpen()).isEqualTo(1);
        assertThat(postings.findById(listed.id()).orElseThrow().missingCount()).isZero();
        assertThat(postings.findById(leftOutOnce.id()).orElseThrow()).satisfies(p -> {
            assertThat(p.missingCount()).isEqualTo(1);
            assertThat(p.closedAt()).isNull();
        });
        assertThat(postings.findById(leftOutTwice.id()).orElseThrow().closedAt()).isEqualTo(later);
        assertThat(postings.findById(alreadyClosed.id()).orElseThrow()).satisfies(p -> {
            assertThat(p.missingCount()).isEqualTo(2);
            assertThat(p.closedAt()).isEqualTo(NOW);
        });
    }

    /** Issue #176: the tick counts boards in the database instead of loading them all. */
    @Test
    void boardHealthCountsEnabledAndFailingBoards() {
        Board failing = newBoard();
        boards.recordFailure(failing.id(), NOW, "500 Internal Server Error");

        List<Board> enabled = boards.findEnabled();
        assertThat(boards.health()).isEqualTo(new BoardRepository.Health(enabled.size(),
                (int) enabled.stream().filter(b -> b.consecutiveFailures() > 0).count()));
        assertThat(boards.health().failing()).isPositive();
    }

    /** A never-checked Workday board pointing nowhere, due at once. */
    private long newWorkdayBoard(String tenant) {
        String token = tenant + "-" + UUID.randomUUID() + ".wd1.Careers";
        assertThat(boards.insertIfAbsent(Source.WORKDAY, token, "Acme")).isTrue();
        return boards.find(Source.WORKDAY, token).orElseThrow().id();
    }

    /** Issue #18: one tick checks at most so many boards, those waiting longest first. */
    @Test
    void dueBoardsAreCappedAndTheLongestWaitingComeFirst() {
        Instant base = Instant.parse("2000-01-01T00:00:00Z");
        Board newest = newBoard();
        Board oldest = newBoard();
        Board middle = newBoard();
        boards.recordNotModified(oldest.id(), base);
        boards.recordNotModified(middle.id(), base.plusSeconds(60));
        boards.recordNotModified(newest.id(), base.plusSeconds(120));

        assertThat(boards.findDue(Instant.now(), 2)).extracting(Board::id).containsExactly(oldest.id(), middle.id());
        assertThat(boards.findDue(Instant.now(), 3)).extracting(Board::id).contains(newest.id());
    }

    @Autowired AppRunRepository appRuns;

    /** Issue #7: a tick whose process died is marked failed once it is clearly orphaned; a live one is left alone. */
    @Test
    void orphanedTicksAreMarkedFailed() {
        Instant now = Instant.now();
        long orphan = ticks.start(now.minus(Duration.ofMinutes(30)));
        long live = ticks.start(now.minusSeconds(30));

        assertThat(ticks.failOrphans(now.minus(Duration.ofMinutes(10)), now)).isPositive();

        assertThat(ticks.findById(orphan)).get().satisfies(t -> {
            assertThat(t.status()).isEqualTo(TickRepository.Status.FAILED);
            assertThat(t.finishedAt()).isNotNull();
        });
        assertThat(ticks.findById(live)).get().extracting(TickRepository.Tick::status)
                .isEqualTo(TickRepository.Status.RUNNING);
    }

    /** Issue #54: a run left without a clean stop is found and counted; a graceful stop marks it. */
    @Test
    void runsWithoutACleanShutdownAreFoundAndCounted() {
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        long earlier = appRuns.start(now.minusSeconds(600), "1.2.0", "aaaaaaa");
        long current = appRuns.start(now, "1.2.0", "bbbbbbb");

        assertThat(appRuns.previous(current)).get().satisfies(run -> {
            assertThat(run.id()).isEqualTo(earlier);
            assertThat(run.stoppedAt()).isNull();
        });
        int before = appRuns.endedWithoutShutdown(now.minusSeconds(3600), current);
        appRuns.stop(earlier, now);

        assertThat(appRuns.previous(current)).get().extracting(AppRunRepository.AppRun::stoppedAt).isEqualTo(now);
        assertThat(appRuns.endedWithoutShutdown(now.minusSeconds(3600), current)).isEqualTo(before - 1);
        appRuns.stop(current, now); // leave nothing behind that looks like a crash
    }
}

package io.github.yuvrajtiwary.earlybird.telegram;

import io.github.yuvrajtiwary.earlybird.common.RateLimiter;
import io.github.yuvrajtiwary.earlybird.persistence.Profile;
import io.github.yuvrajtiwary.earlybird.persistence.User;
import io.github.yuvrajtiwary.earlybird.profiles.ProfileService;
import io.github.yuvrajtiwary.earlybird.profiles.ResumeAnalyzer;
import io.github.yuvrajtiwary.earlybird.profiles.ResumeAnalyzer.ResumeException;
import io.github.yuvrajtiwary.earlybird.profiles.ResumeFacts;
import io.github.yuvrajtiwary.earlybird.telegram.Session.State;
import io.github.yuvrajtiwary.earlybird.telegram.Cards.Card;
import io.github.yuvrajtiwary.earlybird.telegram.api.Document;
import io.github.yuvrajtiwary.earlybird.telegram.api.Message;
import io.github.yuvrajtiwary.earlybird.telegram.api.TelegramApi;
import io.github.yuvrajtiwary.earlybird.telegram.api.TelegramException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resume upload (spec 1.1 journey 2 and section 3.8). A PDF is accepted only right after the consent text
 * was shown: onboarding step 5, or /upload. The file is downloaded into memory, hashed, read, and dropped;
 * only the extracted facts and the hash are saved. Logs carry the user id only, never resume content.
 */
class ResumeUpload {

    private static final Logger log = LoggerFactory.getLogger(ResumeUpload.class);

    static final long MAX_BYTES = 5L * 1024 * 1024;

    private final TelegramApi api;
    private final SessionStore sessions;
    private final ProfileService profiles;
    private final ResumeAnalyzer analyzer;
    private final ProfileFlows flows;
    private final Cards cards;
    private final Semaphore oneAtATime;
    private final Duration waitForTurn;
    private final RateLimiter limiter;

    /**
     * Issue #131: new resumes read per person. Each costs one to three Gemini calls from the day's budget, which
     * tags jobs too, so one person sending PDF after PDF mustn't be able to spend it.
     */
    static final RateLimiter.Bandwidth PER_USER = new RateLimiter.Bandwidth(3, 3 / 86_400.0);
    /** And by everyone together: a burst of 40, then 100 a day, a quarter of the budget. */
    static final RateLimiter.Bandwidth ALL_USERS = new RateLimiter.Bandwidth(40, 100 / 86_400.0);
    static final String ALL_USERS_KEY = "bot:resumes";

    ResumeUpload(TelegramApi api, SessionStore sessions, ProfileService profiles, ResumeAnalyzer analyzer,
            ProfileFlows flows, Cards cards, RateLimiter limiter) {
        this(api, sessions, profiles, analyzer, flows, cards, limiter, new Semaphore(1), Duration.ofSeconds(30));
    }

    ResumeUpload(TelegramApi api, SessionStore sessions, ProfileService profiles, ResumeAnalyzer analyzer,
            ProfileFlows flows, Cards cards, RateLimiter limiter, Semaphore oneAtATime, Duration waitForTurn) {
        this.limiter = limiter;
        this.oneAtATime = oneAtATime;
        this.waitForTurn = waitForTurn;
        this.api = api;
        this.cards = cards;
        this.sessions = sessions;
        this.profiles = profiles;
        this.analyzer = analyzer;
        this.flows = flows;
    }

    /** /upload: show the consent text and wait for a PDF. */
    void prompt(User user, long chatId) {
        sessions.save(user.id(), Session.idle().with(State.AWAITING_RESUME));
        api.sendMessage(chatId, Texts.uploadPrompt(), Keyboards.cancelUpload(), cards.url(Card.SKILLS));
    }

    void onDocument(User user, Message message) {
        long chatId = message.chat().id();
        Session session = sessions.load(user.id());
        if (session.state() != State.ONBOARDING_RESUME && session.state() != State.AWAITING_RESUME) {
            api.sendMessage(chatId, Texts.sendPdfFirst(), null);
            return;
        }
        Document doc = message.document();
        boolean pdf = "application/pdf".equals(doc.mimeType())
                || (doc.fileName() != null && doc.fileName().toLowerCase(Locale.ROOT).endsWith(".pdf"));
        if (!pdf) {
            api.sendMessage(chatId, "Please send your resume as a <b>PDF</b> file.", null);
            return;
        }
        if (doc.fileSize() != null && doc.fileSize() > MAX_BYTES) {
            api.sendMessage(chatId, "That file is over 5 MB. Please send a smaller PDF.", null);
            return;
        }
        // Issue #56: one resume at a time. Each is up to 5 MB, downloaded and parsed in memory on a 512 MB
        // instance, so a burst of uploads must queue rather than stack up; one waiting too long is asked to retry.
        boolean entered;
        try {
            entered = oneAtATime.tryAcquire(waitForTurn.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (!entered) {
            log.info("Resume from user {} turned away: another one was being read", user.id());
            api.sendMessage(chatId, Texts.resumeBusy(), null);
            return;
        }
        try {
            read(user, session, doc, chatId);
        } finally {
            oneAtATime.release();
        }
    }

    private void read(User user, Session session, Document doc, long chatId) {
        // One message: this notice becomes the result, or the problem (issue #45).
        Message reading = api.sendMessage(chatId, "📄 Reading your resume…", null);

        boolean read;
        try {
            read = readInto(user, session, doc, chatId, reading);
        } catch (TelegramException e) {
            throw e; // the reply itself failed; Bot.handle notices a user who blocked the bot
        } catch (RuntimeException e) {
            // Issue #183: anything unexpected (the database, a parser bug) still gets an answer, or the notice stays
            // "Reading…" for good. The class only: a message could quote the resume or the skills.
            log.warn("Resume from user {} failed: {}", user.id(), e.getClass().getName());
            reply(chatId, reading, Texts.resumeFailed(), null);
            return; // stay in this step: they can send it again or skip
        }
        if (!read) {
            return; // stay in this step: they can send another file or skip
        }

        if (session.state() == State.ONBOARDING_RESUME) {
            flows.finish(user, chatId, session); // sends recent matches too
        } else {
            sessions.save(user.id(), Session.idle());
            flows.sendRecentMatches(user); // new skills can mean new matches
        }
    }

    /**
     * Downloads and reads the resume and turns the {@code reading} notice into the result.
     *
     * @return true if it was read, or is the one already read; false if the notice now says why not
     */
    private boolean readInto(User user, Session session, Document doc, long chatId, Message reading) {
        byte[] bytes;
        try {
            bytes = api.downloadFile(api.getFile(doc.fileId()).filePath(), MAX_BYTES);
        } catch (TelegramException e) {
            log.warn("Resume download failed for user {}: {}", user.id(), e.getMessage());
            reply(chatId, reading, "I couldn't download that file from Telegram. Please send it again.", null);
            return false;
        }
        String sha256 = sha256(bytes);
        Profile profile = profiles.find(user.id()).orElseThrow();

        // During setup the all-set card follows straight away, so the resume result goes without its own card.
        String card = session.state() == State.ONBOARDING_RESUME ? null : cards.url(Card.SKILLS);
        if (sha256.equals(profile.resumeSha256())) {
            // same file: no second Gemini call
            reply(chatId, reading, Texts.sameResume(profile), card);
        } else {
            String refusal = refusal(user.id());
            if (refusal != null) {
                log.info("Resume from user {} not read: over the resume limit", user.id());
                reply(chatId, reading, refusal, null);
                return false; // they can skip, or send it again later
            }
            ResumeFacts facts;
            try {
                facts = analyze(user.id(), bytes);
            } catch (ResumeException e) {
                log.info("Resume not read for user {}: {}", user.id(), e.reason());
                reply(chatId, reading, Texts.resumeProblem(e.reason()), null);
                return false;
            }
            profiles.applyResume(user.id(), facts, sha256);
            log.info("Resume read for user {}: {} skills", user.id(), facts.skills().size());
            reply(chatId, reading, Texts.resumeRead(facts, profile.yearsExperience()), card);
        }
        return true;
    }

    /**
     * Issue #183: the limits count resumes Gemini reads, so one it never reads gives both tokens back: a scanned,
     * locked, broken or stuck PDF, and a day whose Gemini budget is used up. The tokens are still taken before the
     * PDF is read, so someone over their limit hears so at once instead of their file taking the reader's one turn.
     * A call Gemini failed keeps them: it may have been sent and counted, and a file that always fails it must not be
     * free to send again and again.
     */
    private ResumeFacts analyze(long userId, byte[] pdf) throws ResumeException {
        String text;
        try {
            text = analyzer.readText(pdf);
        } catch (ResumeException | RuntimeException e) {
            giveBack(userId);
            throw e;
        }
        try {
            return analyzer.parse(text);
        } catch (ResumeException e) {
            if (e.reason() == ResumeException.Reason.AI_BUDGET_USED_UP) {
                giveBack(userId);
            }
            throw e;
        }
    }

    /**
     * Null if this person's new resume may go to Gemini now (and takes it from both limits); otherwise what to tell
     * them. A file already read never gets here: it costs nothing.
     */
    String refusal(long userId) {
        Duration wait = limiter.tryAcquire(perUserKey(userId), PER_USER);
        if (!wait.isZero()) {
            return Texts.resumeLimit(wait);
        }
        if (!limiter.tryAcquire(ALL_USERS_KEY, ALL_USERS).isZero()) {
            limiter.giveBack(perUserKey(userId), PER_USER); // everyone's limit said no, not theirs (issue #183)
            return Texts.resumeProblem(ResumeException.Reason.AI_BUDGET_USED_UP);
        }
        return null;
    }

    /** Undoes {@link #refusal}'s tokens for a resume Gemini didn't read. */
    private void giveBack(long userId) {
        limiter.giveBack(perUserKey(userId), PER_USER);
        limiter.giveBack(ALL_USERS_KEY, ALL_USERS);
    }

    private static String perUserKey(long userId) {
        return ALL_USERS_KEY + ":" + userId;
    }

    /** Turns the "Reading your resume…" notice into {@code html}; sends it new if that edit fails. */
    private void reply(long chatId, Message reading, String html, String card) {
        try {
            api.editMessageText(chatId, reading.messageId(), html, null, card);
        } catch (TelegramException e) {
            log.debug("Could not edit the reading notice: {}", e.getMessage());
            api.sendMessage(chatId, html, null, card);
        }
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

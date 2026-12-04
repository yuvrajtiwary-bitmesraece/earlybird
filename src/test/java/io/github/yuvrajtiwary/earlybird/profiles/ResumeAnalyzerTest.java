package io.github.yuvrajtiwary.earlybird.profiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yuvrajtiwary.earlybird.enrich.GeminiException;
import io.github.yuvrajtiwary.earlybird.enrich.SkillVocabulary;
import io.github.yuvrajtiwary.earlybird.profiles.ResumeAnalyzer.ResumeException;
import io.github.yuvrajtiwary.earlybird.profiles.ResumeAnalyzer.ResumeException.Reason;
import io.github.yuvrajtiwary.earlybird.support.TestPdfs;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ResumeAnalyzerTest {

    /** A parser that records what it would have sent to Gemini. */
    private static final class RecordingParser extends ResumeParser {
        final AtomicReference<String> sent = new AtomicReference<>();
        GeminiException failWith;

        RecordingParser() {
            super(null, SkillVocabulary.fromClasspath(), Clock.systemUTC());
        }

        @Override
        public ResumeFacts parse(String cleanResumeText) {
            sent.set(cleanResumeText);
            if (failWith != null) {
                throw failWith;
            }
            return new ResumeFacts(List.of("Java"), 1.0, 2025, List.of());
        }
    }

    private final RecordingParser parser = new RecordingParser();
    private final ResumeAnalyzer analyzer = new ResumeAnalyzer(parser);

    @Test
    void contactDetailsAreRemovedBeforeAnythingIsSentToGemini() throws Exception {
        analyze(analyzer, TestPdfs.withLines(TestPdfs.FAKE_RESUME));

        assertThat(parser.sent.get())
                .contains("Spring Boot", "CGPA 8.4")
                .doesNotContain("Asha", "@example.com", "98765", "linkedin", "github.com", "560001");
    }

    @Test
    void reportsWhyAResumeCouldNotBeRead() {
        assertReason(TestPdfs.withLines(List.of()), Reason.NO_TEXT);
        assertReason(TestPdfs.pages(List.of(List.of("hidden")), "pw"), Reason.PASSWORD_PROTECTED);
        assertReason("just text".getBytes(StandardCharsets.UTF_8), Reason.NOT_A_PDF);
        assertThat(parser.sent.get()).as("issue #183: these never reach Gemini").isNull();
    }

    @Test
    void geminiProblemsBecomeAFriendlyReason() {
        parser.failWith = new GeminiException(GeminiException.Kind.UNAVAILABLE, "503");
        assertReason(TestPdfs.withLines(TestPdfs.FAKE_RESUME), Reason.AI_BUSY);

        parser.failWith = new GeminiException(GeminiException.Kind.BUDGET_EXHAUSTED, "used up");
        assertReason(TestPdfs.withLines(TestPdfs.FAKE_RESUME), Reason.AI_BUDGET_USED_UP);
    }

    /** Issue #183: whatever PDFBox throws on a malformed file reads as "not a readable PDF", so the bot can answer. */
    @Test
    void anyOtherParserFailureIsNotAReadablePdf() {
        ResumeAnalyzer castFails = new ResumeAnalyzer(parser, pdf -> {
            throw new ClassCastException("COSInteger cannot be cast to COSDictionary");
        }, Duration.ofSeconds(5));
        ResumeAnalyzer nestedTooDeep = new ResumeAnalyzer(parser, pdf -> {
            throw new StackOverflowError();
        }, Duration.ofSeconds(5));

        for (ResumeAnalyzer broken : List.of(castFails, nestedTooDeep)) {
            assertThatThrownBy(() -> broken.readText(new byte[1])).isInstanceOfSatisfying(ResumeException.class,
                    e -> assertThat(e.reason()).isEqualTo(Reason.NOT_A_PDF));
        }
        assertThat(parser.sent.get()).as("nothing went to Gemini").isNull();
    }

    private void assertReason(byte[] pdf, Reason reason) {
        assertThatThrownBy(() -> analyze(analyzer, pdf))
                .isInstanceOfSatisfying(ResumeException.class, e -> assertThat(e.reason()).isEqualTo(reason));
    }

    /** Both steps, as the bot takes them. */
    private static ResumeFacts analyze(ResumeAnalyzer analyzer, byte[] pdf) throws ResumeException {
        return analyzer.parse(analyzer.readText(pdf));
    }

    /**
     * Issue #141: a PDF still parsing at the timeout is abandoned at once, not waited for, and no other PDF is read
     * until it really ends, so a crafted file holds neither the upload nor more than one parse's worth of CPU.
     */
    @Test
    void aStuckPdfIsAbandonedOnTimeAndTheNextWaitsUntilItEnds() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        ResumeAnalyzer slow = new ResumeAnalyzer(parser, pdf -> {
            if (reads.incrementAndGet() == 1) {
                boolean done = false;
                while (!done) { // ignores the interrupt, as PDFBox does
                    try {
                        release.await(10, TimeUnit.SECONDS);
                        done = true;
                    } catch (InterruptedException ignored) {
                        // keep parsing
                    }
                }
            }
            return "Java developer with Spring Boot, SQL and three years of backend work";
        }, Duration.ofMillis(100));

        long start = System.nanoTime();
        assertThatThrownBy(() -> analyze(slow, new byte[1]))
                .isInstanceOfSatisfying(ResumeException.class, e -> assertThat(e.reason()).isEqualTo(Reason.TOO_SLOW));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));

        assertThatThrownBy(() -> analyze(slow, new byte[1])).as("while the first still runs")
                .isInstanceOfSatisfying(ResumeException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.READER_BUSY));

        release.countDown();
        ResumeFacts facts = null;
        for (int i = 0; i < 50 && facts == null; i++) { // the abandoned read ends and gives its turn back
            try {
                facts = analyze(slow, new byte[1]);
            } catch (ResumeException e) {
                assertThat(e.reason()).isEqualTo(Reason.READER_BUSY);
                Thread.sleep(20);
            }
        }
        assertThat(facts).isNotNull();
    }

    /** One resume after another is never turned away as busy: the turn is back before the first answer arrives. */
    @Test
    void resumesOneAfterAnotherAreNeverBusy() throws Exception {
        ResumeAnalyzer quick = new ResumeAnalyzer(parser,
                pdf -> "Java developer with Spring Boot, SQL and three years of backend work", Duration.ofSeconds(5));
        for (int i = 0; i < 200; i++) {
            assertThat(analyze(quick, new byte[1]).skills()).contains("Java");
        }
    }
}

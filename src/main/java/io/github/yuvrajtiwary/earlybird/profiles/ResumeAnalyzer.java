package io.github.yuvrajtiwary.earlybird.profiles;

import io.github.yuvrajtiwary.earlybird.enrich.GeminiException;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;

/**
 * The resume pipeline: PDF → text (limited) → contact details removed → Gemini → {@link ResumeFacts}.
 * Nothing is written to disk except PDFBox's own temp scratch files, which it deletes; the text lives only
 * in memory, from {@link #readText} to {@link #parse}.
 *
 * <p>Issue #141: a PDF still being read after {@link #EXTRACT_TIMEOUT} is abandoned at once; PDFBox ignores
 * interrupts, so its thread may run on, and until it ends no other PDF is read ("lots of resumes are being read").
 * So a crafted PDF can't hold the upload for as long as it parses, and at most one runaway parse uses the CPU.
 */
public class ResumeAnalyzer {

    static final int MAX_PAGES = 5;
    static final int MAX_CHARS = 15_000;
    static final Duration EXTRACT_TIMEOUT = Duration.ofSeconds(20);

    /** Why a resume couldn't be read, so the bot can tell the user something useful. */
    public static final class ResumeException extends Exception {
        public enum Reason { NOT_A_PDF, PASSWORD_PROTECTED, NO_TEXT, TOO_SLOW, READER_BUSY, AI_BUSY, AI_BUDGET_USED_UP }

        private final Reason reason;

        public ResumeException(Reason reason, String message) {
            super(message);
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    /** Reads a PDF's text; tests stand in a slow one. */
    @FunctionalInterface
    interface TextReader {
        String read(byte[] pdf) throws IOException;
    }

    private final ResumeParser parser;
    private final TextReader reader;
    private final Duration timeout;
    /** One PDF read at a time, counting an abandoned one until it really ends. */
    private final Semaphore reading = new Semaphore(1);

    public ResumeAnalyzer(ResumeParser parser) {
        this(parser, pdf -> PdfText.extract(pdf, MAX_PAGES, MAX_CHARS), EXTRACT_TIMEOUT);
    }

    ResumeAnalyzer(ResumeParser parser, TextReader reader, Duration timeout) {
        this.parser = parser;
        this.reader = reader;
        this.timeout = timeout;
    }

    /**
     * The PDF's text with contact details removed, ready for {@link #parse}. In two steps (issue #183) so the bot
     * can tell a resume Gemini never saw, which costs nothing against its resume limits, from one it read.
     */
    public String readText(byte[] pdf) throws ResumeException {
        String text = extractWithTimeout(pdf);
        if (text.strip().length() < 30) {
            throw new ResumeException(ResumeException.Reason.NO_TEXT, "no extractable text (scanned image?)");
        }
        return ContactStripper.strip(text);
    }

    /** Gemini reads the facts from {@code cleanText}, which {@link #readText} returned. */
    public ResumeFacts parse(String cleanText) throws ResumeException {
        try {
            return parser.parse(cleanText);
        } catch (GeminiException e) {
            throw new ResumeException(e.kind() == GeminiException.Kind.BUDGET_EXHAUSTED
                    ? ResumeException.Reason.AI_BUDGET_USED_UP
                    : ResumeException.Reason.AI_BUSY, e.getMessage());
        }
    }

    private String extractWithTimeout(byte[] pdf) throws ResumeException {
        if (!reading.tryAcquire()) {
            throw new ResumeException(ResumeException.Reason.READER_BUSY, "an earlier PDF is still being read");
        }
        CompletableFuture<String> text = new CompletableFuture<>();
        Thread thread;
        try {
            thread = Thread.ofVirtual().name("pdf-text").start(() -> {
                String result = null;
                Throwable failure = null;
                try {
                    result = reader.read(pdf);
                } catch (Throwable e) {
                    failure = e;
                } finally {
                    reading.release(); // only when it really ends, and before the caller hears, so the next PDF can go
                }
                if (failure == null) {
                    text.complete(result);
                } else {
                    text.completeExceptionally(failure);
                }
            });
        } catch (RuntimeException e) {
            reading.release();
            throw e;
        }
        try {
            return text.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            thread.interrupt(); // PDFBox may not notice; the next PDF waits until it ends
            throw new ResumeException(ResumeException.Reason.TOO_SLOW, "PDF took too long to read");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof InvalidPasswordException) {
                throw new ResumeException(ResumeException.Reason.PASSWORD_PROTECTED, "PDF is password-protected");
            }
            // Issue #183: a malformed file can make PDFBox throw more than IOException (a ClassCastException, or a
            // StackOverflowError on deep nesting). Rethrown, it skipped the bot's reply, and "Reading your resume…"
            // stayed on screen with nothing after it.
            throw new ResumeException(ResumeException.Reason.NOT_A_PDF,
                    "not a readable PDF (" + e.getCause().getClass().getSimpleName() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResumeException(ResumeException.Reason.TOO_SLOW, "interrupted");
        }
    }
}

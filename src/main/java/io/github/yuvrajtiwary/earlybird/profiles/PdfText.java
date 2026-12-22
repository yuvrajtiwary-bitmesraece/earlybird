package io.github.yuvrajtiwary.earlybird.profiles;

import java.io.IOException;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

/**
 * Text from a resume PDF with PDFBox 3 (spec section 3.8): only the first pages, capped length, and PDFBox's
 * scratch data in temp files rather than heap ({@code createTempFileOnlyStreamCache}) so an odd PDF can't eat
 * the 512 MB. The PDF is only read, never rendered or executed. The time limit is applied by the caller.
 *
 * <p>Issue #231: PDFBox keeps an object for every character it reads, about half a kilobyte each, and the length
 * cap only trims the finished text. A 2.6 KB PDF that draws 500,000 characters ran the heap out, and the app exits
 * on that. So reading stops once {@link #glyphCap} characters have been read, which keeps it to a few tens of MB,
 * and it stops when the caller gives up on it (an interrupt), which PDFBox on its own ignores.
 */
public final class PdfText {

    /** Characters read per character kept: room for spaces, repeats and text drawn twice for a bold look. */
    static final int GLYPHS_PER_CHAR = 4;
    static final int MIN_GLYPHS = 20_000;

    private PdfText() {}

    /**
     * @throws org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException if the PDF needs a password
     * @throws IOException                                                 if it isn't a readable PDF, has far more
     *                                                                     text than a resume, or the read was
     *                                                                     interrupted
     */
    public static String extract(byte[] pdf, int maxPages, int maxChars) throws IOException {
        try (PDDocument document = Loader.loadPDF(new RandomAccessReadBuffer(pdf), "", null, null,
                IOUtils.createTempFileOnlyStreamCache())) {
            return textOf(document, maxPages, maxChars);
        }
    }

    static String textOf(PDDocument document, int maxPages, int maxChars) throws IOException {
        var stripper = new BoundedStripper(glyphCap(maxChars));
        stripper.setSortByPosition(true);
        stripper.setStartPage(1);
        stripper.setEndPage(Math.min(maxPages, document.getNumberOfPages()));
        String text;
        try {
            text = stripper.getText(document);
        } catch (Stopped e) {
            throw new IOException(e.getMessage());
        }
        return text.length() > maxChars ? text.substring(0, maxChars) : text;
    }

    static long glyphCap(int maxChars) {
        return Math.max(MIN_GLYPHS, (long) GLYPHS_PER_CHAR * maxChars);
    }

    /** Thrown from inside PDFBox to end the read; unchecked, so no PDFBox handler swallows it on the way out. */
    private static final class Stopped extends RuntimeException {
        Stopped(String message) {
            super(message, null, false, false);
        }
    }

    private static final class BoundedStripper extends PDFTextStripper {
        private final long maxGlyphs;
        private long glyphs;

        BoundedStripper(long maxGlyphs) {
            this.maxGlyphs = maxGlyphs;
        }

        @Override
        protected void processOperator(Operator operator, List<COSBase> operands) throws IOException {
            stopIfInterrupted();
            super.processOperator(operator, operands);
        }

        @Override
        protected void processTextPosition(TextPosition text) {
            if (++glyphs > maxGlyphs) {
                throw new Stopped("more than " + maxGlyphs + " characters: not a resume");
            }
            if ((glyphs & 1023) == 0) {
                stopIfInterrupted(); // one text operator can draw any number of characters
            }
            super.processTextPosition(text);
        }

        private static void stopIfInterrupted() {
            if (Thread.currentThread().isInterrupted()) {
                throw new Stopped("interrupted");
            }
        }
    }
}

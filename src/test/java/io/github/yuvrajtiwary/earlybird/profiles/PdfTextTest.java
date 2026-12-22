package io.github.yuvrajtiwary.earlybird.profiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yuvrajtiwary.earlybird.support.TestPdfs;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

class PdfTextTest {

    @Test
    void extractsTheText() throws IOException {
        String text = PdfText.extract(TestPdfs.withLines(TestPdfs.FAKE_RESUME), 5, 15_000);

        assertThat(text).contains("EDUCATION", "Spring Boot", "CGPA 8.4");
    }

    @Test
    void readsOnlyTheFirstPages() throws IOException {
        List<List<String>> pages = new ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            pages.add(List.of("Page marker " + i));
        }

        String text = PdfText.extract(TestPdfs.pages(pages, null), 5, 15_000);

        assertThat(text).contains("Page marker 1", "Page marker 5").doesNotContain("Page marker 6", "Page marker 7");
    }

    @Test
    void capsTheLength() throws IOException {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            lines.add("Line " + i + " with some filler words to make it longer than the cap allows");
        }

        assertThat(PdfText.extract(TestPdfs.withLines(lines), 5, 500)).hasSizeLessThanOrEqualTo(500);
    }

    /** A small compressed page that draws {@code characters} letters on top of each other. */
    private static byte[] drawing(int characters) throws IOException {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            PDResources resources = new PDResources();
            COSName font = resources.add(new PDType1Font(Standard14Fonts.FontName.HELVETICA));
            page.setResources(resources);
            PDStream stream = new PDStream(doc);
            try (OutputStream os = stream.createOutputStream(COSName.FLATE_DECODE)) {
                os.write(("BT /" + font.getName() + " 1 Tf 10 10 Td\n").getBytes(StandardCharsets.US_ASCII));
                byte[] hundred = ("(" + "A".repeat(100) + ") Tj\n").getBytes(StandardCharsets.US_ASCII);
                for (int i = 0; i < characters / 100; i++) {
                    os.write(hundred);
                }
                os.write("ET\n".getBytes(StandardCharsets.US_ASCII));
            }
            page.setContents(stream);
            doc.addPage(page);
            doc.save(out);
            return out.toByteArray();
        }
    }

    /** Issue #231: a few KB that draw more characters than any resume has are refused, not read into the heap. */
    @Test
    void aPdfWithFarMoreTextThanAResumeIsRefused() throws IOException {
        long cap = PdfText.glyphCap(15_000);
        byte[] bomb = drawing((int) cap + 100);

        assertThat(bomb.length).isLessThan(10_000);
        assertThatThrownBy(() -> PdfText.extract(bomb, 5, 15_000)).isInstanceOf(IOException.class)
                .hasMessageContaining("not a resume");
    }

    @Test
    void textUpToTheCapIsStillRead() throws IOException {
        assertThat(PdfText.extract(drawing((int) PdfText.glyphCap(15_000) - 100), 5, 15_000)).hasSize(15_000);
    }

    /** The caller gives up after 20 s and interrupts; PDFBox alone would keep reading. */
    @Test
    void anInterruptedReadStops() throws IOException {
        try (PDDocument document = Loader.loadPDF(drawing(500))) {
            Thread.currentThread().interrupt();
            assertThatThrownBy(() -> PdfText.textOf(document, 5, 15_000)).isInstanceOf(IOException.class)
                    .hasMessageContaining("interrupted");
        } finally {
            Thread.interrupted(); // clear it for the next test
        }
    }

    @Test
    void aPasswordProtectedPdfIsReported() {
        byte[] locked = TestPdfs.pages(List.of(List.of("secret")), "open-sesame");

        assertThatThrownBy(() -> PdfText.extract(locked, 5, 15_000)).isInstanceOf(InvalidPasswordException.class);
    }

    @Test
    void somethingThatIsNotAPdfIsReported() {
        byte[] notPdf = "<html>not a pdf</html>".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> PdfText.extract(notPdf, 5, 15_000)).isInstanceOf(IOException.class);
    }
}

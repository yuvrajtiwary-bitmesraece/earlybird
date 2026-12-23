package io.github.yuvrajtiwary.earlybird.persistence;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Text stored deflated (issue #253). Every byte sent to the database counts against the 5 GB a month Render includes,
 * and a job description is ~5.7 KB of text that deflates to ~45% of that. The first byte says how the rest is packed,
 * so the format can change without guessing at old rows: {@value #ZLIB} is a zlib stream (deflate with a checksum).
 */
final class PackedText {

    static final byte ZLIB = 1;
    /** What {@link #unpack} accepts at most: far above any description, so a broken row can't fill the heap. */
    static final int MAX_UNPACKED_BYTES = 4 * 1024 * 1024;

    private PackedText() {}

    static byte[] pack(String text) {
        if (text == null) {
            return null;
        }
        byte[] input = text.getBytes(StandardCharsets.UTF_8);
        Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION);
        try {
            deflater.setInput(input);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(input.length / 2 + 16);
            out.write(ZLIB);
            byte[] buffer = new byte[8192];
            while (!deflater.finished()) {
                out.write(buffer, 0, deflater.deflate(buffer));
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    static String unpack(byte[] packed) {
        if (packed == null) {
            return null;
        }
        if (packed.length == 0 || packed[0] != ZLIB) {
            throw new IllegalArgumentException("not packed text (format " + (packed.length == 0 ? "none" : packed[0]) + ")");
        }
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(packed, 1, packed.length - 1);
            ByteArrayOutputStream out = new ByteArrayOutputStream(packed.length * 3);
            byte[] buffer = new byte[8192];
            while (!inflater.finished()) {
                int n = inflater.inflate(buffer);
                if (n == 0 && !inflater.finished() && (inflater.needsInput() || inflater.needsDictionary())) {
                    throw new IllegalArgumentException("packed text is cut short");
                }
                if (out.size() + n > MAX_UNPACKED_BYTES) {
                    throw new IllegalArgumentException("packed text unpacks to over " + MAX_UNPACKED_BYTES + " bytes");
                }
                out.write(buffer, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8);
        } catch (DataFormatException e) {
            throw new IllegalArgumentException("packed text is damaged", e);
        } finally {
            inflater.end();
        }
    }
}

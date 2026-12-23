package io.github.yuvrajtiwary.earlybird.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class PackedTextTest {

    private static final String DESCRIPTION = """
            About the role
            We are looking for a Software Engineer to join our payments team in Bengaluru. You will design, build and \
            run services that move money for millions of customers.

            What you'll do
            • Build and own backend services in Java and Kotlin
            • Work with product and design on new features
            • Keep our systems reliable, observable and secure

            What we're looking for
            • 2+ years of experience building backend systems
            • Strong fundamentals in data structures, algorithms and system design
            • Experience with PostgreSQL, Kafka or similar systems is a plus

            We are an equal opportunity employer and value diversity at our company.
            """.repeat(3);

    @Test
    void aDescriptionComesBackAsItWent() {
        assertThat(PackedText.unpack(PackedText.pack(DESCRIPTION))).isEqualTo(DESCRIPTION);
    }

    /** Issue #253: the point of packing. A job description is mostly repeated words. */
    @Test
    void aDescriptionPacksToUnderHalfItsSize() {
        byte[] packed = PackedText.pack(DESCRIPTION);

        assertThat(packed.length).isLessThan(DESCRIPTION.getBytes(StandardCharsets.UTF_8).length / 2);
        assertThat(packed[0]).isEqualTo(PackedText.ZLIB);
    }

    @Test
    void textInAnyScriptSurvives() {
        String hindi = "सॉफ्टवेयर इंजीनियर — बेंगलुरु, 2-4 वर्ष का अनुभव। 🚀 Ünïcödé";

        assertThat(PackedText.unpack(PackedText.pack(hindi))).isEqualTo(hindi);
    }

    @Test
    void nothingStaysNothingAndEmptyStaysEmpty() {
        assertThat(PackedText.pack(null)).isNull();
        assertThat(PackedText.unpack(null)).isNull();
        assertThat(PackedText.unpack(PackedText.pack(""))).isEmpty();
    }

    @Test
    void bytesThatArentPackedTextAreRefused() {
        assertThatThrownBy(() -> PackedText.unpack(new byte[0])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PackedText.unpack("plain text".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("format");
    }

    @Test
    void aDamagedOrCutRowIsRefusedNotMisread() {
        byte[] packed = PackedText.pack(DESCRIPTION);
        byte[] cut = Arrays.copyOf(packed, packed.length / 2);
        byte[] damaged = packed.clone();
        damaged[damaged.length - 1] ^= 0x55; // the checksum at the end no longer matches

        assertThatThrownBy(() -> PackedText.unpack(cut)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PackedText.unpack(damaged)).isInstanceOf(IllegalArgumentException.class);
    }

    /** A row that would unpack to more than any description is refused before it fills the heap. */
    @Test
    void aRowThatUnpacksToTooMuchIsRefused() {
        byte[] bomb = PackedText.pack("a".repeat(PackedText.MAX_UNPACKED_BYTES + 1));

        assertThat(bomb.length).isLessThan(10_000);
        assertThatThrownBy(() -> PackedText.unpack(bomb)).hasMessageContaining("over");
    }
}

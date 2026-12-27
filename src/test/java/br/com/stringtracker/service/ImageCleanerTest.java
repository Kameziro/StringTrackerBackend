package br.com.stringtracker.service;

import br.com.stringtracker.service.ImageCleaner.CleanImage;
import br.com.stringtracker.support.TestImages;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import java.util.stream.Stream;

import static br.com.stringtracker.support.TestImages.SECRET;
import static br.com.stringtracker.support.TestImages.ascii;
import static br.com.stringtracker.support.TestImages.concat;
import static br.com.stringtracker.support.TestImages.contains;
import static br.com.stringtracker.support.TestImages.pngChunk;
import static br.com.stringtracker.support.TestImages.riff;
import static br.com.stringtracker.support.TestImages.segment;
import static br.com.stringtracker.support.TestImages.webpChunk;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImageCleanerTest {

    private static void assertSamePixels(byte[] expected, byte[] actual) {
        BufferedImage a = TestImages.decode(expected);
        BufferedImage b = TestImages.decode(actual);
        assertEquals(a.getWidth(), b.getWidth());
        assertEquals(a.getHeight(), b.getHeight());
        assertArrayEquals(a.getRGB(0, 0, a.getWidth(), a.getHeight(), null, 0, a.getWidth()),
                b.getRGB(0, 0, b.getWidth(), b.getHeight(), null, 0, b.getWidth()));
    }

    /** O cabeçalho TIFF mínimo que o limpador grava com a orientação. */
    private static byte[] minimalTiff(int orientation) {
        return ByteBuffer.allocate(26).put(ascii("MM")).putShort((short) 42).putInt(8).putShort((short) 1)
                .putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) orientation).array();
    }

    @Test
    void jpeg_keepsThePixelsAndTheColorProfile_andNothingElse() {
        CleanImage clean = ImageCleaner.clean(TestImages.phoneJpeg(1));

        assertEquals("image/jpeg", clean.contentType());
        assertEquals("jpg", clean.extension());
        assertFalse(contains(clean.data(), SECRET));
        assertFalse(contains(clean.data(), "Exif"));
        assertTrue(contains(clean.data(), "ICC_PROFILE"));
        assertTrue(contains(clean.data(), "JFIF"));
        // O perfil de cor de teste não é válido, então compara sem ele.
        assertTrue(contains(clean.data(), new String(
                Arrays.copyOfRange(TestImages.jpeg(), 20, TestImages.jpeg().length), StandardCharsets.ISO_8859_1)));
        assertSamePixels(TestImages.jpeg(), ImageCleaner.clean(TestImages.jpeg()).data());
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3, 6, 8})
    void jpeg_keepsOnlyTheOrientationOfTheExif(int orientation) {
        byte[] clean = ImageCleaner.clean(TestImages.phoneJpeg(orientation)).data();

        assertFalse(contains(clean, SECRET));
        assertTrue(contains(clean, new String(segment(0xE1, concat(ascii("Exif\0\0"), minimalTiff(orientation))),
                StandardCharsets.ISO_8859_1)));
        assertArrayEquals(clean, ImageCleaner.clean(clean).data());
    }

    @Test
    void jpeg_dropsTheThumbnailInsideTheJfifHeader() {
        byte[] plain = TestImages.jpeg();
        byte[] jfif = concat(ascii("JFIF\0"), new byte[]{1, 1, 0, 0, 1, 0, 1, 4, 1}, ascii(SECRET + "x"));
        byte[] withThumbnail = concat(Arrays.copyOf(plain, 2), segment(0xE0, jfif), Arrays.copyOfRange(plain, 20, plain.length));

        byte[] clean = ImageCleaner.clean(withThumbnail).data();

        assertFalse(contains(clean, SECRET));
        assertSamePixels(plain, clean);
    }

    @Test
    void png_keepsOnlyWhatIsNeededToRender() {
        CleanImage clean = ImageCleaner.clean(TestImages.taggedPng());

        assertEquals("image/png", clean.contentType());
        assertEquals("png", clean.extension());
        assertFalse(contains(clean.data(), SECRET));
        for (String type : new String[]{"tEXt", "iTXt", "zTXt", "eXIf", "tIME"}) {
            assertFalse(contains(clean.data(), type), type);
        }
        assertArrayEquals(TestImages.png(), clean.data());
    }

    @Test
    void webp_dropsTheMetadataAndFixesTheHeader() {
        CleanImage clean = ImageCleaner.clean(TestImages.taggedWebp(1));

        assertEquals("image/webp", clean.contentType());
        assertEquals("webp", clean.extension());
        assertArrayEquals(
                riff(webpChunk("VP8X", new byte[10]), webpChunk("VP8L", TestImages.webpPixel())), clean.data());
    }

    @Test
    void webp_keepsTheOrientation() {
        byte[] flags = new byte[10];
        flags[0] = 0x08;

        assertArrayEquals(
                riff(webpChunk("VP8X", flags), webpChunk("VP8L", TestImages.webpPixel()), webpChunk("EXIF", minimalTiff(6))),
                ImageCleaner.clean(TestImages.taggedWebp(6)).data());
    }

    @Test
    void animatedWebp_isCleanedInsideEachFrame() {
        byte[] animation = new byte[10];
        animation[0] = 0x02;
        byte[] frame = concat(new byte[16], webpChunk("VP8L", TestImages.webpPixel()));

        byte[] clean = ImageCleaner.clean(riff(webpChunk("VP8X", animation), webpChunk("ANIM", new byte[6]),
                webpChunk("ANMF", concat(frame, webpChunk("note", ascii(SECRET)))))).data();

        assertArrayEquals(
                riff(webpChunk("VP8X", animation), webpChunk("ANIM", new byte[6]), webpChunk("ANMF", frame)), clean);
    }

    @Test
    void plainWebp_staysTheSame() {
        assertArrayEquals(TestImages.webp(), ImageCleaner.clean(TestImages.webp()).data());
    }

    static Stream<byte[]> otherContents() {
        return Stream.of(
                new byte[0],
                new byte[]{(byte) 0xFF},
                ascii("GIF89a; conteudo qualquer"),
                ascii("<svg xmlns='http://www.w3.org/2000/svg'/>"),
                ascii("RIFF\4\0\0\0WAVE"),
                ascii("\0\0\0\30ftypheic\0\0\0\0"));
    }

    @ParameterizedTest
    @MethodSource("otherContents")
    void otherFormats_areRefused(byte[] content) {
        assertEquals("Use JPEG, PNG ou WebP",
                assertThrows(BadRequestException.class, () -> ImageCleaner.clean(content)).getMessage());
    }

    static Stream<byte[]> malformedImages() {
        byte[] png = TestImages.png();
        byte[] brokenCrc = png.clone();
        brokenCrc[20] ^= 1;
        byte[] hugeLength = png.clone();
        Arrays.fill(hugeLength, 33, 37, (byte) 0xFF);
        byte[] hugeRiff = TestImages.webp();
        Arrays.fill(hugeRiff, 4, 8, (byte) 0xFF);
        byte[] hugeWebpChunk = TestImages.webp();
        Arrays.fill(hugeWebpChunk, 16, 20, (byte) 0xFF);
        return Stream.of(
                ascii("\u00ff\u00d8\u00ff"),
                ascii("\u00ff\u00d8\u00ff\u00d9"),
                ascii("\u00ff\u00d8\u00ff\u00e1\0\0"),
                ascii("\u00ff\u00d8\u00ff\u00e1\u00ff\u00ffExif\0\0"),
                brokenCrc,
                hugeLength,
                concat(Arrays.copyOf(png, 33), pngChunk("IEND", new byte[0])),
                concat(Arrays.copyOf(png, 33), pngChunk("ABCD", new byte[0]), Arrays.copyOfRange(png, 33, png.length)),
                hugeRiff,
                hugeWebpChunk,
                ascii("RIFF\4\0\0\0WEBP"),
                riff(webpChunk("VP8X", new byte[10])),
                riff(webpChunk("VP8X", new byte[3]), webpChunk("VP8L", TestImages.webpPixel())),
                riff(webpChunk("ANMF", new byte[4])));
    }

    @ParameterizedTest
    @MethodSource("malformedImages")
    void malformedImages_areRefused(byte[] content) {
        assertThrows(BadRequestException.class, () -> ImageCleaner.clean(content));
    }

    static Stream<byte[]> validImages() {
        return Stream.of(TestImages.phoneJpeg(6), TestImages.taggedPng(), TestImages.taggedWebp(6), TestImages.webp(),
                riff(webpChunk("VP8X", new byte[10]), webpChunk("ANMF",
                        concat(new byte[16], webpChunk("ALPH", new byte[3]), webpChunk("VP8 ", new byte[5])))));
    }

    /** Um EXIF com deslocamentos absurdos é descartado como qualquer outro. */
    @Test
    void brokenExif_doesNotPreventTheUpload() {
        byte[] plain = TestImages.jpeg();
        for (ByteOrder order : new ByteOrder[]{ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
            byte[] tiff = TestImages.exifTiff(6, order);
            for (int size = 0; size < tiff.length; size++) {
                byte[] exif = concat(ascii("Exif\0\0"), Arrays.copyOf(tiff, size));
                assertSamePixels(plain, ImageCleaner.clean(concat(
                        Arrays.copyOf(plain, 2), segment(0xE1, exif), Arrays.copyOfRange(plain, 2, plain.length))).data());
            }
            Arrays.fill(tiff, 4, 8, (byte) 0xFF);
            assertSamePixels(plain, ImageCleaner.clean(concat(Arrays.copyOf(plain, 2),
                    segment(0xE1, concat(ascii("Exif\0\0"), tiff)), Arrays.copyOfRange(plain, 2, plain.length))).data());
        }
    }

    @ParameterizedTest
    @MethodSource("validImages")
    void truncatedOrCorruptedImages_areCleanedOrRefused_neverAnotherError(byte[] image) {
        for (int size = 0; size < image.length; size++) {
            cleanOrRefuse(Arrays.copyOf(image, size));
        }
        Random random = new Random(42);
        for (int round = 0; round < 20_000; round++) {
            byte[] corrupted = image.clone();
            for (int i = 0; i <= random.nextInt(4); i++) {
                corrupted[random.nextInt(corrupted.length)] = (byte) (random.nextBoolean() ? 0xFF : random.nextInt());
            }
            cleanOrRefuse(corrupted);
        }
    }

    private static void cleanOrRefuse(byte[] image) {
        byte[] clean;
        try {
            clean = ImageCleaner.clean(image).data();
        } catch (BadRequestException refused) {
            return;
        }
        assertArrayEquals(clean, ImageCleaner.clean(clean).data());
    }
}

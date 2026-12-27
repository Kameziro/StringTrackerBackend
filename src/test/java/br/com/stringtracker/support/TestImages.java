package br.com.stringtracker.support;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;

/** Imagens pequenas montadas nos testes, com ou sem os metadados que os aparelhos acrescentam. */
public final class TestImages {

    /** Presente em todos os metadados criados aqui: não pode sobrar na imagem gravada. */
    public static final String SECRET = "GPS-23.5505";

    private TestImages() {
    }

    public static byte[] jpeg() {
        return encode("jpg");
    }

    public static byte[] png() {
        return encode("png");
    }

    private static byte[] encode(String format) {
        BufferedImage image = new BufferedImage(24, 16, BufferedImage.TYPE_INT_RGB);
        for (int x = 0; x < 24; x++) {
            for (int y = 0; y < 16; y++) {
                image.setRGB(x, y, x * 10 << 16 | y * 15 << 8 | 90);
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(image, format, out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    public static BufferedImage decode(byte[] image) {
        try {
            return ImageIO.read(new ByteArrayInputStream(image));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** JPEG como o de um celular: EXIF, XMP, IPTC, comentário, miniatura e um vídeo depois do fim. */
    public static byte[] phoneJpeg(int orientation) {
        byte[] plain = jpeg();
        int afterJfif = 4 + ((plain[4] & 0xFF) << 8 | plain[5] & 0xFF);
        return concat(
                Arrays.copyOf(plain, 2),
                segment(0xE1, concat(ascii("Exif\0\0"), exifTiff(orientation, ByteOrder.LITTLE_ENDIAN))),
                Arrays.copyOfRange(plain, 2, afterJfif),
                segment(0xE0, ascii("JFXX\0" + SECRET)),
                segment(0xE1, ascii("http://ns.adobe.com/xap/1.0/\0" + SECRET)),
                segment(0xE2, ascii("MPF\0" + SECRET)),
                segment(0xE2, ascii("ICC_PROFILE\0\1\1cores")),
                segment(0xED, ascii("Photoshop 3.0\0" + SECRET)),
                segment(0xFE, ascii(SECRET)),
                Arrays.copyOfRange(plain, afterJfif, plain.length),
                ascii("ftypmp42" + SECRET));
    }

    /** TIFF com a orientação e um texto; é o conteúdo do EXIF em qualquer dos formatos. */
    public static byte[] exifTiff(int orientation, ByteOrder order) {
        return ByteBuffer.allocate(8 + 2 + 24 + 4 + SECRET.length()).order(order)
                .put(ascii(order == ByteOrder.LITTLE_ENDIAN ? "II" : "MM")).putShort((short) 42).putInt(8)
                .putShort((short) 2)
                .putShort((short) 0x010F).putShort((short) 2).putInt(SECRET.length()).putInt(38)
                .putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) orientation).putShort((short) 0)
                .putInt(0)
                .put(ascii(SECRET))
                .array();
    }

    public static byte[] segment(int marker, byte[] payload) {
        int length = payload.length + 2;
        return concat(new byte[]{(byte) 0xFF, (byte) marker, (byte) (length >> 8), (byte) length}, payload);
    }

    /** PNG com textos, EXIF e data antes da imagem, e dados depois do fim. */
    public static byte[] taggedPng() {
        byte[] plain = png();
        int afterHeader = 8 + 25;
        return concat(
                Arrays.copyOf(plain, afterHeader),
                pngChunk("tEXt", ascii("Comment\0" + SECRET)),
                pngChunk("iTXt", ascii("XML:com.adobe.xmp\0\0\0\0\0" + SECRET)),
                pngChunk("zTXt", ascii("Raw\0\0" + SECRET)),
                pngChunk("eXIf", exifTiff(6, ByteOrder.BIG_ENDIAN)),
                pngChunk("tIME", new byte[7]),
                Arrays.copyOfRange(plain, afterHeader, plain.length),
                ascii(SECRET));
    }

    public static byte[] pngChunk(String type, byte[] data) {
        byte[] typed = concat(ascii(type), data);
        CRC32 crc = new CRC32();
        crc.update(typed);
        return ByteBuffer.allocate(typed.length + 8).putInt(data.length).put(typed).putInt((int) crc.getValue()).array();
    }

    /** WebP estendido, sem perdas, com EXIF e XMP. */
    public static byte[] taggedWebp(int orientation) {
        byte[] flags = {0x0C, 0, 0, 0, 0, 0, 0, 0, 0, 0};
        return concat(riff(
                        webpChunk("VP8X", flags),
                        webpChunk("VP8L", webpPixel()),
                        webpChunk("EXIF", exifTiff(orientation, ByteOrder.LITTLE_ENDIAN)),
                        webpChunk("XMP ", ascii(SECRET)),
                        webpChunk("abcd", ascii(SECRET))),
                ascii(SECRET));
    }

    public static byte[] webp() {
        return riff(webpChunk("VP8L", webpPixel()));
    }

    /** Um pixel codificado em VP8L. */
    public static byte[] webpPixel() {
        return new byte[]{0x2F, 0, 0, 0, 0, 0x07, 0x10, (byte) 0xFD, (byte) 0x8F, (byte) 0xFE, 0x07, 0x22, (byte) 0xA2,
                (byte) 0xFF, 0x01};
    }

    public static byte[] webpChunk(String type, byte[] data) {
        return ByteBuffer.allocate(8 + data.length + data.length % 2).order(ByteOrder.LITTLE_ENDIAN)
                .put(ascii(type)).putInt(data.length).put(data).array();
    }

    public static byte[] riff(byte[]... chunks) {
        byte[] body = concat(chunks);
        return ByteBuffer.allocate(12 + body.length).order(ByteOrder.LITTLE_ENDIAN)
                .put(ascii("RIFF")).putInt(4 + body.length).put(ascii("WEBP")).put(body).array();
    }

    public static boolean contains(byte[] image, String text) {
        return new String(image, StandardCharsets.ISO_8859_1).contains(text);
    }

    public static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    public static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }
}

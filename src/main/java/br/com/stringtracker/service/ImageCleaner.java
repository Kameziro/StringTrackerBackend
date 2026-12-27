package br.com.stringtracker.service;

import jakarta.ws.rs.BadRequestException;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.zip.CRC32;

/**
 * Deixa na imagem só o que é preciso para exibi-la, sem recomprimir: saem local, data, aparelho, comentários, miniaturas
 * e o que vier depois do fim do arquivo. O tipo vem do conteúdo, não do que o cliente declarou.
 */
final class ImageCleaner {

    record CleanImage(byte[] data, String contentType, String extension) {
    }

    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    private static final Set<String> PNG_CHUNKS = Set.of(
            "IHDR", "PLTE", "tRNS", "IDAT", "IEND",
            "gAMA", "cHRM", "sRGB", "iCCP", "cICP", "mDCV", "cLLI",
            "acTL", "fcTL", "fdAT");
    private static final Set<String> WEBP_CHUNKS = Set.of("VP8X", "VP8 ", "VP8L", "ALPH", "ANIM", "ANMF", "ICCP");
    private static final Set<String> WEBP_FRAME_CHUNKS = Set.of("VP8 ", "VP8L", "ALPH");
    private static final int WEBP_EXIF_FLAG = 0x08;
    private static final int WEBP_XMP_FLAG = 0x04;
    private static final int ANMF_HEADER = 16;

    private static final int NORMAL_ORIENTATION = 1;

    private final byte[] in;
    private final Output out;

    private ImageCleaner(byte[] in) {
        this.in = in;
        this.out = new Output(in.length + 64);
    }

    /** 400 se o conteúdo não é JPEG, PNG ou WebP, ou se está corrompido. */
    static CleanImage clean(byte[] image) {
        ImageCleaner cleaner = new ImageCleaner(image);
        if (cleaner.startsWith(0, image.length, new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF})) {
            cleaner.cleanJpeg();
            return new CleanImage(cleaner.out.toByteArray(), "image/jpeg", "jpg");
        }
        if (cleaner.startsWith(0, image.length, PNG_SIGNATURE)) {
            cleaner.cleanPng();
            return new CleanImage(cleaner.out.toByteArray(), "image/png", "png");
        }
        if (image.length >= 12 && cleaner.fourCc(0).equals("RIFF") && cleaner.fourCc(8).equals("WEBP")) {
            cleaner.cleanWebp();
            return new CleanImage(cleaner.out.toByteArray(), "image/webp", "webp");
        }
        throw new BadRequestException("Use JPEG, PNG ou WebP");
    }

    // JPEG: marcadores FF xx; os segmentos têm tamanho em 2 bytes, que inclui os próprios 2 bytes.

    private void cleanJpeg() {
        int pos = 2;
        out.write(in, 0, 2);
        int orientation = NORMAL_ORIENTATION;
        boolean orientationWritten = false;
        boolean frame = false;
        boolean scan = false;
        while (true) {
            require(pos + 2 <= in.length && u8(pos) == 0xFF);
            int marker = u8(pos + 1);
            if (marker == 0xFF) {
                pos++;
                continue;
            }
            if (marker == 0xD9) {
                require(frame && scan);
                out.write(in, pos, 2);
                return;
            }
            require(marker >= 0xC0 && !(marker >= 0xD0 && marker <= 0xD8) && !(marker >= 0xF0 && marker <= 0xFD));
            require(pos + 4 <= in.length);
            int length = u16(pos + 2);
            int end = pos + 2 + length;
            require(length >= 2 && end <= in.length);
            int payload = pos + 4;

            if (marker >= 0xE0 && marker <= 0xEF || marker == 0xFE) {
                if (marker == 0xE0 && startsWith(payload, end, ascii("JFIF\0")) && end - payload >= 14) {
                    // Só o cabeçalho JFIF, sem a miniatura que pode vir depois dele.
                    out.write(new byte[]{(byte) 0xFF, (byte) 0xE0, 0, 16}, 0, 4);
                    out.write(in, payload, 12);
                    out.write(new byte[2], 0, 2);
                } else if (marker == 0xE2 && startsWith(payload, end, ascii("ICC_PROFILE\0"))
                        || marker == 0xEE && startsWith(payload, end, ascii("Adobe"))) {
                    out.write(in, pos, end - pos);
                } else if (marker == 0xE1 && orientation == NORMAL_ORIENTATION
                        && startsWith(payload, end, ascii("Exif\0\0"))) {
                    orientation = tiffOrientation(payload + 6, end);
                }
                pos = end;
                continue;
            }

            if (!orientationWritten) {
                orientationWritten = true;
                if (orientation != NORMAL_ORIENTATION) {
                    byte[] tiff = orientationTiff(orientation);
                    out.write(new byte[]{(byte) 0xFF, (byte) 0xE1, 0, (byte) (2 + 6 + tiff.length)}, 0, 4);
                    out.write(ascii("Exif\0\0"), 0, 6);
                    out.write(tiff, 0, tiff.length);
                }
            }
            if (marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                frame = true;
            }
            if (marker == 0xDA) {
                require(frame);
                scan = true;
                end = endOfScan(end);
            }
            out.write(in, pos, end - pos);
            pos = end;
        }
    }

    /** Os dados da imagem vão até o próximo marcador; FF 00 é um FF da imagem e FF D0 a D7 são reinícios. */
    private int endOfScan(int pos) {
        while (pos + 1 < in.length) {
            if (u8(pos) == 0xFF) {
                int next = u8(pos + 1);
                if (next != 0x00 && !(next >= 0xD0 && next <= 0xD7)) {
                    return pos;
                }
                pos += 2;
            } else {
                pos++;
            }
        }
        throw malformed();
    }

    // PNG: tamanho (4 bytes), tipo (4), dados e CRC (4).

    private void cleanPng() {
        int pos = PNG_SIGNATURE.length;
        out.write(in, 0, pos);
        boolean first = true;
        boolean data = false;
        while (true) {
            require(in.length - pos >= 12);
            long length = u32(pos);
            require(length <= in.length - pos - 12);
            int end = pos + 12 + (int) length;
            String type = fourCc(pos + 4);
            require(first == type.equals("IHDR"));
            if (first) {
                require(length == 13 && u32(pos + 8) > 0 && u32(pos + 12) > 0);
                first = false;
            }
            if (PNG_CHUNKS.contains(type)) {
                CRC32 crc = new CRC32();
                crc.update(in, pos + 4, (int) length + 4);
                require(crc.getValue() == u32(end - 4));
                out.write(in, pos, end - pos);
            } else {
                // Inicial minúscula = opcional. Sem um pedaço obrigatório desconhecido, a imagem não abriria.
                require(Character.isLowerCase(type.charAt(0)));
            }
            data |= type.equals("IDAT");
            if (type.equals("IEND")) {
                require(data);
                return;
            }
            pos = end;
        }
    }

    // WebP: um RIFF; cada pedaço tem tipo (4 bytes), tamanho (4, little-endian) e dados completados até um número par.

    private void cleanWebp() {
        long declared = u32le(4);
        require(declared >= 4 && declared <= in.length - 8);
        out.write(in, 0, 12);
        copyWebpChunks(12, 8 + (int) declared, WEBP_CHUNKS);
        out.setU32le(4, out.size() - 8);
    }

    private void copyWebpChunks(int pos, int end, Set<String> allowed) {
        boolean topLevel = allowed == WEBP_CHUNKS;
        int flagsAt = -1;
        int orientation = NORMAL_ORIENTATION;
        boolean first = true;
        boolean image = false;
        while (pos < end) {
            require(end - pos >= 8);
            String type = fourCc(pos);
            long length = u32le(pos + 4);
            int payload = pos + 8;
            require(length <= end - payload);
            int payloadEnd = payload + (int) length;

            if (type.equals("VP8X")) {
                require(first && topLevel && length == 10);
                flagsAt = out.size() + 8;
            }
            if (type.equals("EXIF") && topLevel) {
                orientation = tiffOrientation(
                        startsWith(payload, payloadEnd, ascii("Exif\0\0")) ? payload + 6 : payload, payloadEnd);
            }
            if (type.equals("ANMF") && topLevel) {
                require(length > ANMF_HEADER);
                int chunkAt = out.size();
                out.write(in, pos, 8 + ANMF_HEADER);
                copyWebpChunks(payload + ANMF_HEADER, payloadEnd, WEBP_FRAME_CHUNKS);
                out.setU32le(chunkAt + 4, out.size() - chunkAt - 8);
                image = true;
            } else if (allowed.contains(type)) {
                out.write(in, pos, payloadEnd - pos);
                if (length % 2 != 0) {
                    out.write(0);
                }
                image |= length > 0 && (type.equals("VP8 ") || type.equals("VP8L"));
            }
            first = false;
            // O último pedaço pode vir sem o byte que o completa.
            pos = payloadEnd + (int) (length % 2);
        }
        require(image);
        if (flagsAt >= 0) {
            int flags = out.get(flagsAt) & ~(WEBP_EXIF_FLAG | WEBP_XMP_FLAG);
            if (orientation != NORMAL_ORIENTATION) {
                byte[] tiff = orientationTiff(orientation);
                int chunkAt = out.size();
                out.write(ascii("EXIF\0\0\0\0"), 0, 8);
                out.write(tiff, 0, tiff.length);
                out.setU32le(chunkAt + 4, tiff.length);
                flags |= WEBP_EXIF_FLAG;
            }
            out.set(flagsAt, flags);
        }
    }

    // EXIF: um TIFF, do qual só interessa a orientação (tag 0x0112 do primeiro diretório).

    /** 1 (normal) se não há orientação ou o EXIF está corrompido: ele será descartado de qualquer jeito. */
    private int tiffOrientation(int start, int end) {
        boolean little = startsWith(start, end, new byte[]{'I', 'I', 42, 0});
        if (!little && !startsWith(start, end, new byte[]{'M', 'M', 0, 42}) || end - start < 8) {
            return NORMAL_ORIENTATION;
        }
        long directory = little ? u32le(start + 4) : u32(start + 4);
        if (directory > end - start - 2) {
            return NORMAL_ORIENTATION;
        }
        int pos = start + (int) directory;
        int entries = little ? u16le(pos) : u16(pos);
        pos += 2;
        for (int i = 0; i < entries && end - pos >= 12; i++, pos += 12) {
            if ((little ? u16le(pos) : u16(pos)) == 0x0112) {
                int value = little ? u16le(pos + 8) : u16(pos + 8);
                return value >= 1 && value <= 8 ? value : NORMAL_ORIENTATION;
            }
        }
        return NORMAL_ORIENTATION;
    }

    private static byte[] orientationTiff(int orientation) {
        return ByteBuffer.allocate(26)
                .put(new byte[]{'M', 'M', 0, 42}).putInt(8)
                .putShort((short) 1)
                .putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) orientation).putShort((short) 0)
                .putInt(0)
                .array();
    }

    private boolean startsWith(int pos, int end, byte[] expected) {
        if (end - pos < expected.length) {
            return false;
        }
        for (int i = 0; i < expected.length; i++) {
            if (in[pos + i] != expected[i]) {
                return false;
            }
        }
        return true;
    }

    private int u8(int pos) {
        return in[pos] & 0xFF;
    }

    private int u16(int pos) {
        return u8(pos) << 8 | u8(pos + 1);
    }

    private int u16le(int pos) {
        return u8(pos + 1) << 8 | u8(pos);
    }

    private long u32(int pos) {
        return (long) u16(pos) << 16 | u16(pos + 2);
    }

    private long u32le(int pos) {
        return (long) u16le(pos + 2) << 16 | u16le(pos);
    }

    private String fourCc(int pos) {
        return new String(in, pos, 4, StandardCharsets.ISO_8859_1);
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw malformed();
        }
    }

    private static BadRequestException malformed() {
        return new BadRequestException("A imagem está corrompida ou incompleta");
    }

    /** Permite acertar um tamanho ou um indicador depois de escrever o que vem na sequência. */
    private static final class Output extends ByteArrayOutputStream {

        Output(int capacity) {
            super(capacity);
        }

        int get(int at) {
            return buf[at] & 0xFF;
        }

        void set(int at, int value) {
            buf[at] = (byte) value;
        }

        void setU32le(int at, int value) {
            for (int i = 0; i < 4; i++) {
                set(at + i, value >>> (8 * i));
            }
        }
    }
}

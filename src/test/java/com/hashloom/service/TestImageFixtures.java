package com.hashloom.service;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 測試用真實格式圖片產生器（JPEG、PNG、JFIF、WEBP VP8L/VP8X 與含 EXIF DateTimeOriginal 之 JPEG）。
 */
public final class TestImageFixtures {

    private TestImageFixtures() {
    }

    public static Path writePng(Path path, int width, int height, Color color) throws IOException {
        Files.createDirectories(path.getParent());
        BufferedImage image = createSolidImage(width, height, color);
        ImageIO.write(image, "png", path.toFile());
        return path;
    }

    public static Path writeJpeg(Path path, int width, int height, Color color) throws IOException {
        Files.createDirectories(path.getParent());
        BufferedImage image = createSolidImage(width, height, color);
        ImageIO.write(image, "jpg", path.toFile());
        return path;
    }

    /**
     * 產生含真實 APP1 EXIF DateTimeOriginal 標籤之 JPEG 檔案（格式："yyyy:MM:dd HH:mm:ss"）。
     */
    public static Path writeJpegWithExifDate(
            Path path,
            int width,
            int height,
            Color color,
            String exifDateTimeOriginal) throws IOException {
        Files.createDirectories(path.getParent());
        BufferedImage image = createSolidImage(width, height, color);
        ByteArrayOutputStream jpegOut = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", jpegOut);
        byte[] rawJpeg = jpegOut.toByteArray();

        if (rawJpeg.length < 2 || rawJpeg[0] != (byte) 0xFF || rawJpeg[1] != (byte) 0xD8) {
            throw new IOException("Generated JPEG missing SOI marker");
        }

        byte[] app1Segment = buildExifApp1Segment(exifDateTimeOriginal);
        ByteArrayOutputStream combined = new ByteArrayOutputStream(rawJpeg.length + app1Segment.length);
        combined.write(rawJpeg, 0, 2); // SOI
        combined.write(app1Segment);
        combined.write(rawJpeg, 2, rawJpeg.length - 2);

        Files.write(path, combined.toByteArray());
        return path;
    }

    /**
     * 產生合法最小 WEBP（VP8L 無損標頭）測試檔。
     */
    public static Path writeWebpVp8l(Path path, int width, int height) throws IOException {
        Files.createDirectories(path.getParent());
        int packed = ((width - 1) & 0x3FFF) | (((height - 1) & 0x3FFF) << 14);
        ByteBuffer buffer = ByteBuffer.allocate(26).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(18); // 4 (WEBP) + 4 (VP8L) + 4 (size) + 5 (payload) + 1 (pad)
        buffer.put("WEBP".getBytes(StandardCharsets.US_ASCII));
        buffer.put("VP8L".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(5);
        buffer.put((byte) 0x2F);
        buffer.putInt(packed);
        buffer.put((byte) 0x00); // RIFF even-byte padding
        Files.write(path, buffer.array());
        return path;
    }

    /**
     * 產生合法最小 WEBP（VP8X 擴充標頭）測試檔。
     */
    public static Path writeWebpVp8x(Path path, int width, int height) throws IOException {
        Files.createDirectories(path.getParent());
        int wMinus1 = width - 1;
        int hMinus1 = height - 1;
        ByteBuffer buffer = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(22); // 4 (WEBP) + 4 (VP8X) + 4 (size) + 10 (payload)
        buffer.put("WEBP".getBytes(StandardCharsets.US_ASCII));
        buffer.put("VP8X".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(10);
        buffer.putInt(0); // flags
        buffer.put((byte) (wMinus1 & 0xFF));
        buffer.put((byte) ((wMinus1 >>> 8) & 0xFF));
        buffer.put((byte) ((wMinus1 >>> 16) & 0xFF));
        buffer.put((byte) (hMinus1 & 0xFF));
        buffer.put((byte) ((hMinus1 >>> 8) & 0xFF));
        buffer.put((byte) ((hMinus1 >>> 16) & 0xFF));
        Files.write(path, buffer.array());
        return path;
    }

    /**
     * 產生完整可解碼之純色無損 WEBP（RFC 9649 VP8L）測試檔，可供 ImageIO／DisplayHelper 實際解碼渲染。
     */
    public static Path writeDecodableWebp(Path path, int width, int height, Color color) throws IOException {
        Files.createDirectories(path.getParent());
        int packed = ((width - 1) & 0x3FFF) | (((height - 1) & 0x3FFF) << 14);

        // LSB-first VP8L bitstream:
        // transform=0 (1b), color_cache=0 (1b), meta_prefix=0 (1b),
        // followed by 5 simple 1-symbol prefix codes (G, R, B, A, Distance), each 11 bits:
        // [is_simple=1 (1b), num_symbols-1=0 (1b), is_first_8bits=1 (1b), symbol (8b)]
        long bits = 0L;
        int bitPos = 3; // first 3 bits are 0
        int[] symbols = new int[]{
                color.getGreen() & 0xFF,
                color.getRed() & 0xFF,
                color.getBlue() & 0xFF,
                color.getAlpha() & 0xFF,
                0
        };
        for (int sym : symbols) {
            long code = 0b101L | ((long) sym << 3); // LSB-first: bit0=1 (simple), bit1=0 (1 sym), bit2=1 (8-bit)
            bits |= (code << bitPos);
            bitPos += 11;
        }
        byte[] bitstream = new byte[8];
        for (int i = 0; i < 8; i++) {
            bitstream[i] = (byte) ((bits >>> (i * 8)) & 0xFF);
        }

        int payloadSize = 1 + 4 + bitstream.length; // 13 bytes
        int paddedPayload = payloadSize + (payloadSize & 1); // 14 bytes (RIFF even-byte aligned)
        int riffSize = 4 + 4 + 4 + paddedPayload;

        ByteBuffer buffer = ByteBuffer.allocate(8 + riffSize).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(riffSize);
        buffer.put("WEBP".getBytes(StandardCharsets.US_ASCII));
        buffer.put("VP8L".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(payloadSize);
        buffer.put((byte) 0x2F);
        buffer.putInt(packed);
        buffer.put(bitstream);
        if ((payloadSize & 1) == 1) {
            buffer.put((byte) 0x00);
        }
        Files.write(path, buffer.array());
        return path;
    }

    private static BufferedImage createSolidImage(int width, int height, Color color) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(color);
            graphics.fillRect(0, 0, width, height);
        } finally {
            graphics.dispose();
        }
        return image;
    }

    /**
     * 建立最小大端序（MM）TIFF/EXIF APP1 區段：IFD0 -> ExifIFD(0x8769) -> DateTimeOriginal(0x9003)。
     */
    private static byte[] buildExifApp1Segment(String dateString) {
        byte[] dateBytes = (dateString + "\0").getBytes(StandardCharsets.US_ASCII);
        // TIFF layout (offsets relative to TIFF header start):
        // 0..7:   TIFF Header (MM, 0x002A, offset=8)
        // 8..25:  IFD0 (count=1, entry=12 bytes, nextIFD=0) -> 2 + 12 + 4 = 18 bytes (ends at 26)
        // 26..43: ExifSubIFD (count=1, entry=12 bytes, nextIFD=0) -> 18 bytes (ends at 44)
        // 44..:   DateTimeOriginal ASCII string
        int ifd0Offset = 8;
        int exifIfdOffset = 26;
        int dateValueOffset = 44;
        int tiffLength = dateValueOffset + dateBytes.length;

        ByteBuffer tiff = ByteBuffer.allocate(tiffLength).order(ByteOrder.BIG_ENDIAN);
        // TIFF header
        tiff.put((byte) 'M').put((byte) 'M');
        tiff.putShort((short) 0x002A);
        tiff.putInt(ifd0Offset);

        // IFD0: 1 entry (ExifIFDPointer = 0x8769, LONG = 4, count = 1, value = exifIfdOffset)
        tiff.putShort((short) 1);
        tiff.putShort((short) 0x8769);
        tiff.putShort((short) 4);
        tiff.putInt(1);
        tiff.putInt(exifIfdOffset);
        tiff.putInt(0); // next IFD offset = 0

        // ExifSubIFD: 1 entry (DateTimeOriginal = 0x9003, ASCII = 2, count = dateBytes.length, offset = dateValueOffset)
        tiff.putShort((short) 1);
        tiff.putShort((short) 0x9003);
        tiff.putShort((short) 2);
        tiff.putInt(dateBytes.length);
        tiff.putInt(dateValueOffset);
        tiff.putInt(0); // next IFD offset = 0

        // DateTimeOriginal ASCII value
        tiff.put(dateBytes);

        byte[] exifHeader = "Exif\0\0".getBytes(StandardCharsets.US_ASCII);
        int payloadLength = 2 + exifHeader.length + tiffLength;
        ByteBuffer app1 = ByteBuffer.allocate(2 + payloadLength).order(ByteOrder.BIG_ENDIAN);
        app1.put((byte) 0xFF).put((byte) 0xE1);
        app1.putShort((short) payloadLength);
        app1.put(exifHeader);
        app1.put(tiff.array());
        return app1.array();
    }
}

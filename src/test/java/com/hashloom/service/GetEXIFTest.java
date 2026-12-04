package com.hashloom.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 驗證 GetEXIF 對所有支援格式（JPEG/JPG/PNG/WEBP/JFIF）之寬高解析、EXIF 建立時間讀取與回退檔案修改時間。
 */
class GetEXIFTest {

    @TempDir
    Path tempDir;

    @Test
    void extractsDimensionsForAllSupportedFormatsAndFallsBackToFileModifiedTimeWhenNoExif() throws Exception {
        GetEXIF getEXIF = new GetEXIF();
        LocalDateTime expectedFallback = LocalDateTime.of(2025, 3, 10, 9, 15, 30);
        FileTime fixedFileTime = FileTime.from(expectedFallback.atZone(ZoneId.systemDefault()).toInstant());

        Path jpeg = TestImageFixtures.writeJpeg(tempDir.resolve("photo.jpeg"), 320, 200, Color.RED);
        Path png = TestImageFixtures.writePng(tempDir.resolve("canvas.png"), 240, 180, Color.BLUE);
        Path jfif = TestImageFixtures.writeJpeg(tempDir.resolve("web.jfif"), 400, 250, Color.GREEN);
        Path webpVp8l = TestImageFixtures.writeWebpVp8l(tempDir.resolve("lossless.webp"), 512, 384);
        Path webpVp8x = TestImageFixtures.writeWebpVp8x(tempDir.resolve("extended.WEBP"), 640, 480);

        for (Path file : new Path[]{jpeg, png, jfif, webpVp8l, webpVp8x}) {
            Files.setLastModifiedTime(file, fixedFileTime);
        }

        GetEXIF.ImageMetadata jpegMeta = getEXIF.extract(jpeg);
        assertEquals(320, jpegMeta.width());
        assertEquals(200, jpegMeta.length());
        assertEquals(expectedFallback, jpegMeta.dateCreate().truncatedTo(ChronoUnit.SECONDS));

        GetEXIF.ImageMetadata pngMeta = getEXIF.extract(png);
        assertEquals(240, pngMeta.width());
        assertEquals(180, pngMeta.length());
        assertEquals(expectedFallback, pngMeta.dateCreate().truncatedTo(ChronoUnit.SECONDS));

        GetEXIF.ImageMetadata jfifMeta = getEXIF.extract(jfif);
        assertEquals(400, jfifMeta.width());
        assertEquals(250, jfifMeta.length());
        assertEquals(expectedFallback, jfifMeta.dateCreate().truncatedTo(ChronoUnit.SECONDS));

        GetEXIF.ImageMetadata vp8lMeta = getEXIF.extract(webpVp8l);
        assertEquals(512, vp8lMeta.width());
        assertEquals(384, vp8lMeta.length());
        assertEquals(expectedFallback, vp8lMeta.dateCreate().truncatedTo(ChronoUnit.SECONDS));

        GetEXIF.ImageMetadata vp8xMeta = getEXIF.extract(webpVp8x);
        assertEquals(640, vp8xMeta.width());
        assertEquals(480, vp8xMeta.length());
        assertEquals(expectedFallback, vp8xMeta.dateCreate().truncatedTo(ChronoUnit.SECONDS));
    }

    @Test
    void prefersExifDateTimeOriginalOverFileModifiedTime() throws Exception {
        GetEXIF getEXIF = new GetEXIF();
        Path exifJpg = TestImageFixtures.writeJpegWithExifDate(
                tempDir.resolve("camera.jpg"),
                300,
                225,
                Color.ORANGE,
                "2024:05:15 14:30:45");

        // 將檔案修改時間設為完全不同年份，確認 GetEXIF 優先採用 EXIF 拍攝時間
        LocalDateTime differentModifiedTime = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
        Files.setLastModifiedTime(
                exifJpg,
                FileTime.from(differentModifiedTime.atZone(ZoneId.systemDefault()).toInstant()));

        GetEXIF.ImageMetadata meta = getEXIF.extract(exifJpg);
        assertEquals(300, meta.width());
        assertEquals(225, meta.length());
        assertEquals(LocalDateTime.of(2024, 5, 15, 14, 30, 45), meta.dateCreate());
    }

    @Test
    void throwsIoExceptionForCorruptedNonImageFile() throws Exception {
        GetEXIF getEXIF = new GetEXIF();
        Path corrupted = tempDir.resolve("broken.jpg");
        Files.writeString(corrupted, "not a valid image payload");
        assertThrows(IOException.class, () -> getEXIF.extract(corrupted));
    }
}

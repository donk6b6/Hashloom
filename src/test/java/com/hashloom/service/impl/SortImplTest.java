package com.hashloom.service.impl;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.SortMode;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.service.Sort;
import com.hashloom.service.SortTool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 SortImpl（搭配真實 SQLite BasicInfoRepo 與 SortTool）：
 * isLibraryEmpty()、全庫查詢（含 not yet／done／need update）與指定 ImageHash 篩選查詢。
 */
class SortImplTest {

    @TempDir
    Path tempDir;

    private BasicInfoRepo basicInfoRepo;
    private Sort sortService;

    @BeforeEach
    void initSortService() {
        SQLiteConnection connection = SQLiteConnection.inDirectory(tempDir);
        connection.initialize();
        basicInfoRepo = new BasicInfoRepo(connection);
        sortService = new SortImpl(basicInfoRepo, new SortTool());
    }

    @Test
    void isLibraryEmpty_reflectsDatabaseState() {
        assertTrue(sortService.isLibraryEmpty());
        assertTrue(sortService.isDatabaseEmpty());
        assertTrue(sortService.getSortedImages(SortMode.DATE_DESC).isEmpty());

        basicInfoRepo.insertIgnore(new ImageInfo(
                "hash-only-1",
                "C:\\Lib\\one.png",
                LocalDateTime.of(2026, 2, 1, 12, 0),
                1000,
                1000,
                ImageStatus.NOT_YET));

        assertFalse(sortService.isLibraryEmpty());
        assertFalse(sortService.isDatabaseEmpty());
    }

    @Test
    void getSortedImages_includesAllThreeStatusesAndAppliesAllFourSortModes() {
        ImageInfo notYetImg = new ImageInfo(
                "hash-notyet",
                "C:\\Lib\\notyet.jpg",
                LocalDateTime.of(2026, 3, 1, 9, 0),
                2000, 1000, // ratio 0.5 (tall)
                ImageStatus.NOT_YET);
        ImageInfo doneImg = new ImageInfo(
                "hash-done",
                "C:\\Lib\\done.png",
                LocalDateTime.of(2026, 1, 15, 9, 0),
                1000, 1000, // ratio 1.0 (square)
                ImageStatus.DONE);
        ImageInfo needUpdateImg = new ImageInfo(
                "hash-update",
                "C:\\Lib\\update.webp",
                LocalDateTime.of(2026, 2, 20, 9, 0),
                1000, 2000, // ratio 2.0 (wide)
                ImageStatus.NEED_UPDATE);

        assertEquals(3, basicInfoRepo.insertIgnoreAll(List.of(notYetImg, doneImg, needUpdateImg)));

        assertEquals(
                List.of("hash-notyet", "hash-update", "hash-done"),
                sortService.getSortedImages(SortMode.DATE_DESC).stream().map(ImageInfo::getImageHash).toList());
        assertEquals(
                List.of("hash-done", "hash-update", "hash-notyet"),
                sortService.getSortedImages(SortMode.DATE_ASC).stream().map(ImageInfo::getImageHash).toList());
        assertEquals(
                List.of("hash-notyet", "hash-done", "hash-update"),
                sortService.getSortedImages(SortMode.EQUAL_WIDTH).stream().map(ImageInfo::getImageHash).toList());
        assertEquals(
                List.of("hash-update", "hash-done", "hash-notyet"),
                sortService.getSortedImages(SortMode.EQUAL_HEIGHT).stream().map(ImageInfo::getImageHash).toList());
    }

    @Test
    void getSortedImagesByHashes_filtersAndSortsSafely() {
        basicInfoRepo.insertIgnoreAll(List.of(
                new ImageInfo("h1", "C:\\Lib\\1.jpg", LocalDateTime.of(2026, 1, 1, 8, 0), 1000, 500, ImageStatus.DONE),
                new ImageInfo("h2", "C:\\Lib\\2.png", LocalDateTime.of(2026, 2, 1, 8, 0), 1000, 2000, ImageStatus.NEED_UPDATE),
                new ImageInfo("h3", "C:\\Lib\\3.jfif", LocalDateTime.of(2026, 3, 1, 8, 0), 1000, 1000, ImageStatus.NOT_YET)));

        assertTrue(sortService.getSortedImagesByHashes(null, SortMode.DATE_DESC).isEmpty());
        assertTrue(sortService.getSortedImagesByHashes(List.of(), SortMode.DATE_DESC).isEmpty());
        assertTrue(sortService.getSortedImagesByHashes(List.of("non-existent"), SortMode.DATE_DESC).isEmpty());

        List<ImageInfo> filteredDesc = sortService.getSortedImagesByHashes(
                Arrays.asList("h1", "h3", "h1", null, "unknown"), SortMode.DATE_DESC);
        assertEquals(List.of("h3", "h1"), filteredDesc.stream().map(ImageInfo::getImageHash).toList());

        List<ImageInfo> filteredEqualHeight = sortService.getSortedImagesByHashes(
                List.of("h1", "h2"), SortMode.EQUAL_HEIGHT);
        assertEquals(List.of("h2", "h1"), filteredEqualHeight.stream().map(ImageInfo::getImageHash).toList());
    }
}

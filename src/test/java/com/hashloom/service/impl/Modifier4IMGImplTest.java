package com.hashloom.service.impl;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.ImageTagInfo;
import com.hashloom.model.TagInfo;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.ImageTagMatch;
import com.hashloom.repository.ImageTagRepo;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.repository.TagDefRepo;
import com.hashloom.service.Modifier4IMG;
import com.hashloom.service.TestImageFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 Modifier4IMGImpl（搭配真實 SQLite BasicInfoRepo、TagDefRepo 與 ImageTagRepo）：
 * 單圖基本資訊查詢、全域標籤與關聯狀態合併查詢、手動標記 IsManual = 1 寫入、防背景覆寫保護與非破壞性儲存。
 */
class Modifier4IMGImplTest {

    @TempDir
    Path tempDir;

    private BasicInfoRepo basicInfoRepo;
    private TagDefRepo tagDefRepo;
    private ImageTagRepo imageTagRepo;
    private Modifier4IMG modifier;

    @BeforeEach
    void setUp() {
        SQLiteConnection connection = SQLiteConnection.inDirectory(tempDir.resolve("appdata"));
        connection.initialize();
        basicInfoRepo = new BasicInfoRepo(connection);
        tagDefRepo = new TagDefRepo(connection);
        imageTagRepo = new ImageTagRepo(connection);
        modifier = new Modifier4IMGImpl(basicInfoRepo, tagDefRepo, imageTagRepo);
    }

    @Test
    void getImageInfo_and_getTagsForImage_mergeGlobalTagsWithAssignedStatesAndHandleMissingSafely() {
        TagInfo t1 = tagDefRepo.insertTag("少女", true).orElseThrow();
        TagInfo t2 = tagDefRepo.insertTag("海灘", true).orElseThrow();
        TagInfo t3 = tagDefRepo.insertTag("新標籤尚未算完", false).orElseThrow();

        ImageInfo img = new ImageInfo(
                "hash-img-01",
                null,
                null,
                "C:\\Gallery\\01.png",
                LocalDateTime.of(2026, 5, 10, 14, 30),
                1200,
                1600,
                ImageStatus.DONE);
        basicInfoRepo.insertIgnore(img);

        // 僅對前兩個標籤寫入關聯（模擬 t3 為剛新增尚未背景補算之標籤）
        imageTagRepo.upsertBackgroundBatch(List.of(
                new ImageTagMatch("hash-img-01", t1.getTagId(), true),
                new ImageTagMatch("hash-img-01", t2.getTagId(), false)));

        assertTrue(modifier.getImageInfo(null).isEmpty());
        assertTrue(modifier.getImageInfo("   ").isEmpty());
        assertTrue(modifier.getImageInfo("unknown-hash").isEmpty());
        assertEquals("C:\\Gallery\\01.png", modifier.getImageInfo("  hash-img-01  ").orElseThrow().getFilePath());

        assertTrue(modifier.getTagsForImage(null).isEmpty());
        assertTrue(modifier.getTagsForImage("   ").isEmpty());
        assertTrue(modifier.getTagsForImage("unknown-hash").isEmpty());

        List<ImageTagInfo> tags = modifier.getTagsForImage("hash-img-01");
        assertEquals(3, tags.size(), "應回傳全部全域標籤之狀態");

        assertEquals(t1.getTagId(), tags.get(0).getTagId());
        assertEquals("少女", tags.get(0).getTagName());
        assertTrue(tags.get(0).isMatch());
        assertFalse(tags.get(0).isManual());

        assertEquals(t2.getTagId(), tags.get(1).getTagId());
        assertEquals("海灘", tags.get(1).getTagName());
        assertFalse(tags.get(1).isMatch());
        assertFalse(tags.get(1).isManual());

        assertEquals(t3.getTagId(), tags.get(2).getTagId());
        assertEquals("新標籤尚未算完", tags.get(2).getTagName());
        assertFalse(tags.get(2).isMatch(), "尚未建立 ImageTag 關聯之全域標籤預設應為 isMatch = false");
        assertFalse(tags.get(2).isManual(), "尚未建立 ImageTag 關聯之全域標籤預設應為 isManual = false");
    }

    @Test
    void manualUpdatesWriteIsManualOne_protectAgainstBackgroundOverwrite_andNeverModifyDiskFile() throws Exception {
        Path diskImage = TestImageFixtures.writePng(tempDir.resolve("Artwork/reference.png"), 240, 180, Color.PINK);
        FileTime fixedModifiedTime = FileTime.from(Instant.parse("2025-11-20T08:15:30Z"));
        Files.setLastModifiedTime(diskImage, fixedModifiedTime);
        byte[] originalBytes = Files.readAllBytes(diskImage);

        ImageInfo imageInfo = new ImageInfo(
                "sha-disk-ref",
                null,
                null,
                diskImage.toString(),
                LocalDateTime.of(2025, 11, 20, 16, 15, 30),
                180,
                240,
                ImageStatus.DONE);
        basicInfoRepo.insertIgnore(imageInfo);

        TagInfo girl = tagDefRepo.insertTag("少女", true).orElseThrow();
        TagInfo beach = tagDefRepo.insertTag("海灘", true).orElseThrow();
        TagInfo night = tagDefRepo.insertTag("夜景", true).orElseThrow();
        TagInfo cyberpunk = tagDefRepo.insertTag("賽博龐克", false).orElseThrow();

        // 初始 AI 推論：少女=true, 海灘=true, 夜景=false（IsManual = 0）
        imageTagRepo.upsertBackgroundBatch(List.of(
                new ImageTagMatch("sha-disk-ref", girl.getTagId(), true),
                new ImageTagMatch("sha-disk-ref", beach.getTagId(), true),
                new ImageTagMatch("sha-disk-ref", night.getTagId(), false)));

        // 1. 單筆手動取消「海灘」（false, IsManual = 1）與批次手動勾選「夜景」及「賽博龐克」
        modifier.updateManualTag("sha-disk-ref", beach.getTagId(), false);

        Map<Integer, Boolean> batchUpdates = new LinkedHashMap<>();
        batchUpdates.put(night.getTagId(), true);
        batchUpdates.put(cyberpunk.getTagId(), true);
        batchUpdates.put(99999, true); // 不存在之 TagId 應安全略過不觸發外鍵錯誤
        batchUpdates.put(null, true);
        batchUpdates.put(girl.getTagId(), null);
        modifier.updateManualTags("sha-disk-ref", batchUpdates);

        // 無效 imageHash 亦安全略過
        modifier.updateManualTag("missing-hash", girl.getTagId(), false);
        modifier.updateManualTags("missing-hash", Map.of(girl.getTagId(), false));

        // 2. 模擬後續背景重算嘗試將全部標籤反向覆寫
        imageTagRepo.upsertBackgroundBatch(List.of(
                new ImageTagMatch("sha-disk-ref", girl.getTagId(), false),      // AI 標籤 -> 允許更新為 false
                new ImageTagMatch("sha-disk-ref", beach.getTagId(), true),      // 手動取消 -> 受保護維持 false
                new ImageTagMatch("sha-disk-ref", night.getTagId(), false),     // 手動勾選 -> 受保護維持 true
                new ImageTagMatch("sha-disk-ref", cyberpunk.getTagId(), false))); // 手動勾選 -> 受保護維持 true

        Map<Integer, ImageTagInfo> byId = new LinkedHashMap<>();
        for (ImageTagInfo item : modifier.getTagsForImage("sha-disk-ref")) {
            byId.put(item.getTagId(), item);
        }

        assertFalse(byId.get(girl.getTagId()).isMatch(), "未手動編輯之 AI 標籤允許背景更新");
        assertFalse(byId.get(girl.getTagId()).isManual());

        assertFalse(byId.get(beach.getTagId()).isMatch(), "手動取消之標籤絕不可被背景覆寫");
        assertTrue(byId.get(beach.getTagId()).isManual());

        assertTrue(byId.get(night.getTagId()).isMatch(), "手動新增之標籤絕不可被背景覆寫");
        assertTrue(byId.get(night.getTagId()).isManual());

        assertTrue(byId.get(cyberpunk.getTagId()).isMatch());
        assertTrue(byId.get(cyberpunk.getTagId()).isManual());

        // 3. 使用者可再次手動切換同一標籤（true -> false），仍維持 IsManual = 1
        modifier.updateManualTag("sha-disk-ref", night.getTagId(), false);
        ImageTagInfo nightAfterToggle = imageTagRepo.find("sha-disk-ref", night.getTagId()).orElseThrow();
        assertFalse(nightAfterToggle.isMatch());
        assertTrue(nightAfterToggle.isManual());

        // 4. 驗證非破壞性儲存（AC-B3 #2）：磁碟原始檔案內容與修改時間完全未被更動
        assertEquals(fixedModifiedTime, Files.getLastModifiedTime(diskImage));
        assertArrayEquals(originalBytes, Files.readAllBytes(diskImage));
    }
}

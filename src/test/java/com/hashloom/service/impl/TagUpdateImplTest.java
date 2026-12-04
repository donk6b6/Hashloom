package com.hashloom.service.impl;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.TagInfo;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.repository.TagDefRepo;
import com.hashloom.service.TagUpdate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 TagUpdateImpl（搭配真實 SQLiteConnection、TagDefRepo 與 BasicInfoRepo）：
 * 首次建庫寫入預設標籤冪等性、全域標籤查詢、新標籤驗證、以及單一交易內寫入 TextVector = NULL 並僅將 done 轉為 need update。
 */
class TagUpdateImplTest {

    @TempDir
    Path tempDir;

    private SQLiteConnection sqliteConnection;
    private TagDefRepo tagDefRepo;
    private BasicInfoRepo basicInfoRepo;
    private TagUpdate tagUpdate;

    @BeforeEach
    void setUp() {
        sqliteConnection = SQLiteConnection.inDirectory(tempDir.resolve("appdata"));
        sqliteConnection.initialize();
        tagDefRepo = new TagDefRepo(sqliteConnection);
        basicInfoRepo = new BasicInfoRepo(sqliteConnection);
        tagUpdate = new TagUpdateImpl(sqliteConnection, tagDefRepo, basicInfoRepo);
    }

    @Test
    void initDefaultTags_seedsBuiltInTagsWithNullVectorsWhenEmpty_andIsIdempotent() {
        assertTrue(tagUpdate.getAllTags().isEmpty());

        tagUpdate.initDefaultTags();

        List<TagInfo> seeded = tagUpdate.getAllTags();
        assertEquals(TagUpdateImpl.DEFAULT_TAG_NAMES.size(), seeded.size());
        assertEquals(
                TagUpdateImpl.DEFAULT_TAG_NAMES,
                seeded.stream().map(TagInfo::getTagName).toList());
        assertTrue(seeded.stream().allMatch(TagInfo::isDefault), "預設標籤之 IsDefault 必須全數為 1");
        assertEquals(seeded, tagDefRepo.findWithoutTextVector(), "預設標籤初始 TextVector 必須為 NULL");

        // 重複呼叫 initDefaultTags() 不可重複寫入
        tagUpdate.initDefaultTags();
        assertEquals(TagUpdateImpl.DEFAULT_TAG_NAMES.size(), tagUpdate.getAllTags().size());
    }

    @Test
    void initDefaultTags_doesNotSeedDefaultsWhenTableAlreadyContainsCustomTag() {
        tagDefRepo.insertTag("自訂首發標籤", false);

        tagUpdate.initDefaultTags();

        List<TagInfo> allTags = tagUpdate.getAllTags();
        assertEquals(1, allTags.size());
        assertEquals("自訂首發標籤", allTags.get(0).getTagName());
        assertFalse(allTags.get(0).isDefault());
    }

    @Test
    void isValidNewTag_and_addGlobalTag_trimWhitespace_enforceCaseInsensitiveUniqueness_andProtectNotYetImages() {
        tagUpdate.initDefaultTags();
        // 先模擬預設標籤已完成文字向量計算
        for (TagInfo tag : tagUpdate.getAllTags()) {
            assertTrue(tagDefRepo.updateTextVector(tag.getTagId(), new float[]{0.5f, 0.5f, 0.5f, 0.5f}));
        }
        assertFalse(tagDefRepo.hasTagsWithoutTextVector());

        // 寫入三種狀態之圖片：2 張 done、2 張 not yet、1 張 need update
        basicInfoRepo.insertIgnoreAll(List.of(
                image("hash-done-1", ImageStatus.DONE),
                image("hash-done-2", ImageStatus.DONE),
                image("hash-notyet-1", ImageStatus.NOT_YET),
                image("hash-notyet-2", ImageStatus.NOT_YET),
                image("hash-needupdate-1", ImageStatus.NEED_UPDATE)));

        // 無效與重複名稱檢查
        assertFalse(tagUpdate.isValidNewTag(null));
        assertFalse(tagUpdate.isValidNewTag(""));
        assertFalse(tagUpdate.isValidNewTag("   \t\n  "));
        assertFalse(tagUpdate.isValidNewTag("少女"));
        assertFalse(tagUpdate.isValidNewTag("  少女  "));
        assertTrue(tagUpdate.addGlobalTag(null).isEmpty());
        assertTrue(tagUpdate.addGlobalTag("   ").isEmpty());
        assertTrue(tagUpdate.addGlobalTag("少女").isEmpty());

        // 無效或重複寫入被略過時，不得更動既有 done 圖片之狀態
        assertEquals(2L, basicInfoRepo.countByStatus(ImageStatus.DONE));
        assertEquals(2L, basicInfoRepo.countByStatus(ImageStatus.NOT_YET));
        assertEquals(1L, basicInfoRepo.countByStatus(ImageStatus.NEED_UPDATE));

        // 有效新標籤（含首尾空白與英文大小寫驗證）
        assertTrue(tagUpdate.isValidNewTag("  Cyberpunk  "));
        Optional<TagInfo> createdOpt = tagUpdate.addGlobalTag("  Cyberpunk  ");
        assertTrue(createdOpt.isPresent());
        TagInfo created = createdOpt.get();
        assertEquals("Cyberpunk", created.getTagName());
        assertFalse(created.isDefault(), "使用者新增標籤之 IsDefault 必須為 0");

        // 新標籤之 TextVector 必須為 NULL
        assertEquals(List.of(created), tagDefRepo.findWithoutTextVector());

        // 大小寫不同視為重複
        assertFalse(tagUpdate.isValidNewTag("cyberpunk"));
        assertFalse(tagUpdate.isValidNewTag("  CYBERPUNK "));
        assertTrue(tagUpdate.addGlobalTag("cyberpunk").isEmpty());

        // 驗證僅將 Status = 'done' 轉為 'need update'，嚴格保護 'not yet' 新圖不被誤改
        assertEquals(0L, basicInfoRepo.countByStatus(ImageStatus.DONE));
        assertEquals(3L, basicInfoRepo.countByStatus(ImageStatus.NEED_UPDATE));
        assertEquals(2L, basicInfoRepo.countByStatus(ImageStatus.NOT_YET));
        assertEquals(ImageStatus.NEED_UPDATE, basicInfoRepo.findByImageHash("hash-done-1").orElseThrow().getStatus());
        assertEquals(ImageStatus.NEED_UPDATE, basicInfoRepo.findByImageHash("hash-done-2").orElseThrow().getStatus());
        assertEquals(ImageStatus.NOT_YET, basicInfoRepo.findByImageHash("hash-notyet-1").orElseThrow().getStatus());
        assertEquals(ImageStatus.NOT_YET, basicInfoRepo.findByImageHash("hash-notyet-2").orElseThrow().getStatus());
    }

    @Test
    void addGlobalTag_rollsBackTagInsertionWhenStatusUpdateFailsInSingleTransaction() {
        basicInfoRepo.insertIgnore(image("hash-done-tx", ImageStatus.DONE));

        BasicInfoRepo failingBasicInfoRepo = new BasicInfoRepo(sqliteConnection) {
            @Override
            public int updateStatusWhereCurrent(
                    Connection connection,
                    ImageStatus currentStatus,
                    ImageStatus nextStatus) throws SQLException {
                throw new SQLException("Simulated status update failure inside transaction");
            }
        };

        TagUpdate txTagUpdate = new TagUpdateImpl(sqliteConnection, tagDefRepo, failingBasicInfoRepo);

        assertThrows(RuntimeException.class, () -> txTagUpdate.addGlobalTag("原子交易測試標籤"));

        // 驗證單一交易回滾：TagDef 不得殘留未提交的新標籤，且 BasicInfo 狀態維持 done
        assertFalse(tagDefRepo.existsByName("原子交易測試標籤"), "狀態更新失敗時，同交易內新增之標籤必須一併回滾");
        assertTrue(tagDefRepo.findAll().isEmpty());
        assertEquals(ImageStatus.DONE, basicInfoRepo.findByImageHash("hash-done-tx").orElseThrow().getStatus());
    }

    private static ImageInfo image(String hash, ImageStatus status) {
        return new ImageInfo(
                hash,
                null,
                null,
                "C:\\Gallery\\" + hash + ".png",
                LocalDateTime.of(2026, 4, 1, 10, 0),
                1080,
                1920,
                status);
    }
}

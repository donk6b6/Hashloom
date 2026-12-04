package com.hashloom.repository;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.TagInfo;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 BasicInfoRepo：完整 CRUD、INSERT OR IGNORE 去重不重置既有 Status = 'done'、
 * 以及更新 Status 時保護 not yet 新圖。
 */
class BasicInfoRepoTest extends SQLiteTestSupport {

    @Test
    void crudAndQueriesWorkEndToEnd() {
        assertTrue(basicInfoRepo.isEmpty());
        assertEquals(0L, basicInfoRepo.count());

        LocalDateTime created = LocalDateTime.of(2025, 3, 15, 9, 45, 30);
        ImageInfo img1 = new ImageInfo("hash-001", null, null, "C:\\Img\\001.jpg", created, 1200, 800, ImageStatus.NOT_YET);
        ImageInfo img2 = image("hash-002", "C:\\Img\\002.png", ImageStatus.DONE);
        ImageInfo img3 = image("hash-003", "C:\\Img\\003.webp", ImageStatus.NEED_UPDATE);

        assertTrue(basicInfoRepo.insertIgnore(img1));
        assertEquals(2, basicInfoRepo.insertIgnoreAll(List.of(img2, img3)));

        assertFalse(basicInfoRepo.isEmpty());
        assertEquals(3L, basicInfoRepo.count());
        assertEquals(1L, basicInfoRepo.countByStatus(ImageStatus.NOT_YET));
        assertEquals(1L, basicInfoRepo.countByStatus(ImageStatus.DONE));
        assertEquals(1L, basicInfoRepo.countByStatus(ImageStatus.NEED_UPDATE));

        Optional<ImageInfo> byHash = basicInfoRepo.findByImageHash("hash-001");
        assertTrue(byHash.isPresent());
        assertEquals("C:\\Img\\001.jpg", byHash.get().getFilePath());
        assertEquals(created, byHash.get().getDateCreate());
        assertEquals(1200, byHash.get().getLength());
        assertEquals(800, byHash.get().getWidth());
        assertNull(byHash.get().getDHash());
        assertNull(byHash.get().getPHash());
        assertEquals(ImageStatus.NOT_YET, byHash.get().getStatus());

        assertTrue(basicInfoRepo.findByFilePath("C:\\Img\\002.png").isPresent());
        assertTrue(basicInfoRepo.existsByFilePath("C:\\Img\\002.png"));
        assertFalse(basicInfoRepo.existsByFilePath("C:\\Img\\missing.png"));
        assertEquals(Set.of("C:\\Img\\001.jpg", "C:\\Img\\002.png", "C:\\Img\\003.webp"),
                basicInfoRepo.findAllFilePaths());

        assertEquals(List.of("hash-001"),
                basicInfoRepo.findByStatus(ImageStatus.NOT_YET).stream().map(ImageInfo::getImageHash).toList());
        assertEquals(3, basicInfoRepo.findAll().size());

        // 狀態更新（單筆、批次與條件更新）
        assertTrue(basicInfoRepo.updateStatus("hash-001", ImageStatus.DONE));
        assertEquals(ImageStatus.DONE, basicInfoRepo.findByImageHash("hash-001").orElseThrow().getStatus());

        assertEquals(2, basicInfoRepo.updateStatusAll(List.of("hash-001", "hash-002", "missing"), ImageStatus.NEED_UPDATE));
        assertEquals(3L, basicInfoRepo.countByStatus(ImageStatus.NEED_UPDATE));

        // 限制 limit 撈取
        assertEquals(2, basicInfoRepo.findByStatus(ImageStatus.NEED_UPDATE, 2).size());

        // 刪除
        assertTrue(basicInfoRepo.deleteByImageHash("hash-003"));
        assertFalse(basicInfoRepo.deleteByImageHash("hash-003"));
        assertTrue(basicInfoRepo.findByImageHash("hash-003").isEmpty());
        assertEquals(2L, basicInfoRepo.count());
    }

    @Test
    void duplicateImportDoesNotResetDoneStatusOrCascadeDeleteChildren() {
        // 既有已完成圖片 + 快取向量 + 手動標籤
        ImageInfo doneImage = image("sha-done-1", "C:\\AlbumA\\cat.jpg", ImageStatus.DONE);
        assertTrue(basicInfoRepo.insertIgnore(doneImage));
        embeddingRepo.upsert("sha-done-1", new float[]{0.5f, 0.5f});
        TagInfo tag = tagDefRepo.insertTag("cat", false).orElseThrow();
        imageTagRepo.updateManual("sha-done-1", tag.getTagId(), true);

        // 情境 1：相同 ImageHash、不同 FilePath（跨資料夾相同內容複本）重新以 not yet 匯入
        ImageInfo duplicateHash = image("sha-done-1", "C:\\AlbumB\\cat_copy.jpg", ImageStatus.NOT_YET);
        assertFalse(basicInfoRepo.insertIgnore(duplicateHash));

        // 情境 2：不同 ImageHash、相同 FilePath 重新以 not yet 匯入
        ImageInfo duplicatePath = image("sha-other-2", "C:\\AlbumA\\cat.jpg", ImageStatus.NOT_YET);
        assertFalse(basicInfoRepo.insertIgnore(duplicatePath));

        // 批次匯入混合新圖與重複圖
        ImageInfo brandNew = image("sha-new-3", "C:\\AlbumB\\dog.jpg", ImageStatus.NOT_YET);
        assertEquals(1, basicInfoRepo.insertIgnoreAll(List.of(duplicateHash, duplicatePath, brandNew)));

        // 驗證既有圖片維持 Status = 'done'、原 FilePath，且快取向量與手動標籤完好無損
        ImageInfo preserved = basicInfoRepo.findByImageHash("sha-done-1").orElseThrow();
        assertEquals(ImageStatus.DONE, preserved.getStatus());
        assertEquals("C:\\AlbumA\\cat.jpg", preserved.getFilePath());
        assertTrue(embeddingRepo.exists("sha-done-1"));
        assertTrue(imageTagRepo.find("sha-done-1", tag.getTagId()).orElseThrow().isManual());
        assertTrue(imageTagRepo.find("sha-done-1", tag.getTagId()).orElseThrow().isMatch());
    }

    @Test
    void updateStatusWhereCurrentOnlyTransitionsDoneToNeedUpdateAndProtectsNotYet() {
        basicInfoRepo.insertIgnoreAll(List.of(
                image("img-done-1", ImageStatus.DONE),
                image("img-done-2", ImageStatus.DONE),
                image("img-new-1", ImageStatus.NOT_YET)));

        int updated = basicInfoRepo.updateStatusWhereCurrent(ImageStatus.DONE, ImageStatus.NEED_UPDATE);
        assertEquals(2, updated);

        assertEquals(ImageStatus.NEED_UPDATE, basicInfoRepo.findByImageHash("img-done-1").orElseThrow().getStatus());
        assertEquals(ImageStatus.NEED_UPDATE, basicInfoRepo.findByImageHash("img-done-2").orElseThrow().getStatus());
        assertEquals(ImageStatus.NOT_YET, basicInfoRepo.findByImageHash("img-new-1").orElseThrow().getStatus());
    }
}

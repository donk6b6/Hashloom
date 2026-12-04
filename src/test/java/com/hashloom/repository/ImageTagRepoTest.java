package com.hashloom.repository;

import com.hashloom.model.ImageStatus;
import com.hashloom.model.ImageTagInfo;
import com.hashloom.model.TagInfo;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 ImageTagRepo：單圖／多標籤查詢、手動更新（IsManual = 1），
 * 以及背景批次寫入嚴格保護 IsManual = 1 不被覆蓋（同時允許更新 IsManual = 0）。
 */
class ImageTagRepoTest extends SQLiteTestSupport {

    @Test
    void backgroundBatchUpsertProtectsManualTagsAndUpdatesAiTags() {
        basicInfoRepo.insertIgnore(image("img-1", ImageStatus.DONE));
        TagInfo tagManualTrue = tagDefRepo.insertTag("少女", true).orElseThrow();
        TagInfo tagManualFalse = tagDefRepo.insertTag("海灘", true).orElseThrow();
        TagInfo tagAi = tagDefRepo.insertTag("泳裝", false).orElseThrow();
        TagInfo tagNew = tagDefRepo.insertTag("夜景", false).orElseThrow();

        // 先由背景寫入 AI 推論結果（IsManual = 0）
        assertEquals(3, imageTagRepo.upsertBackgroundBatch(List.of(
                new ImageTagMatch("img-1", tagManualTrue.getTagId(), false),
                new ImageTagMatch("img-1", tagManualFalse.getTagId(), true),
                new ImageTagMatch("img-1", tagAi.getTagId(), false))));

        // 使用者於 Modifier4IMG 手動覆寫前兩個標籤（IsManual = 1）
        imageTagRepo.updateManualAll("img-1", Map.of(
                tagManualTrue.getTagId(), true,
                tagManualFalse.getTagId(), false));

        // 後續背景批次重算嘗試翻轉全部標籤並新增一個未有紀錄之標籤
        int affected = imageTagRepo.upsertBackgroundBatch(List.of(
                new ImageTagMatch("img-1", tagManualTrue.getTagId(), false), // 應受 IsManual = 1 保護
                new ImageTagMatch("img-1", tagManualFalse.getTagId(), true), // 應受 IsManual = 1 保護
                new ImageTagMatch("img-1", tagAi.getTagId(), true),          // IsManual = 0 -> 允許更新為 true
                new ImageTagMatch("img-1", tagNew.getTagId(), true)));       // 新紀錄 -> 新增且 IsManual = 0

        assertEquals(2, affected, "Only the AI-owned row and the new row should be affected");

        ImageTagInfo preservedTrue = imageTagRepo.find("img-1", tagManualTrue.getTagId()).orElseThrow();
        assertTrue(preservedTrue.isMatch());
        assertTrue(preservedTrue.isManual());

        ImageTagInfo preservedFalse = imageTagRepo.find("img-1", tagManualFalse.getTagId()).orElseThrow();
        assertFalse(preservedFalse.isMatch());
        assertTrue(preservedFalse.isManual());

        ImageTagInfo updatedAi = imageTagRepo.find("img-1", tagAi.getTagId()).orElseThrow();
        assertTrue(updatedAi.isMatch());
        assertFalse(updatedAi.isManual());

        ImageTagInfo insertedNew = imageTagRepo.find("img-1", tagNew.getTagId()).orElseThrow();
        assertTrue(insertedNew.isMatch());
        assertFalse(insertedNew.isManual());
    }

    @Test
    void queryByImageHashAndMultiTagMatchingWorkCorrectly() {
        basicInfoRepo.insertIgnoreAll(List.of(
                image("img-a", ImageStatus.DONE),
                image("img-b", ImageStatus.DONE),
                image("img-c", ImageStatus.DONE)));
        TagInfo girl = tagDefRepo.insertTag("少女", true).orElseThrow();
        TagInfo beach = tagDefRepo.insertTag("海灘", true).orElseThrow();
        TagInfo swimsuit = tagDefRepo.insertTag("泳裝", false).orElseThrow();

        imageTagRepo.upsertBackgroundBatch(List.of(
                new ImageTagMatch("img-a", girl.getTagId(), true),
                new ImageTagMatch("img-a", beach.getTagId(), true),
                new ImageTagMatch("img-a", swimsuit.getTagId(), false),
                new ImageTagMatch("img-b", girl.getTagId(), true),
                new ImageTagMatch("img-b", beach.getTagId(), false),
                new ImageTagMatch("img-b", swimsuit.getTagId(), true),
                new ImageTagMatch("img-c", girl.getTagId(), true),
                new ImageTagMatch("img-c", beach.getTagId(), true),
                new ImageTagMatch("img-c", swimsuit.getTagId(), true)));

        // 單圖關聯查詢
        List<ImageTagInfo> imgATags = imageTagRepo.findByImageHash("img-a");
        assertEquals(3, imgATags.size());
        assertEquals("少女", imgATags.get(0).getTagName());
        assertTrue(imgATags.get(0).isMatch());

        // 多標籤 AND 關聯查詢
        assertEquals(Set.of("img-a", "img-c"),
                imageTagRepo.findImageHashesMatchingAll(List.of(girl.getTagId(), beach.getTagId())));
        assertEquals(Set.of("img-c"),
                imageTagRepo.findImageHashesMatchingAll(List.of(girl.getTagId(), beach.getTagId(), swimsuit.getTagId())));
        assertEquals(Set.of("img-a", "img-b", "img-c"),
                imageTagRepo.findImageHashesMatchingAll(List.of(girl.getTagId())));
        assertTrue(imageTagRepo.findImageHashesMatchingAll(List.of()).isEmpty());
    }
}

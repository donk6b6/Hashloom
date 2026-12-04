package com.hashloom.repository;

import com.hashloom.model.ImageStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 EmbeddingRepo：圖片特徵向量（BLOB）單筆／批次新增與更新、單筆／批次查詢與刪除。
 */
class EmbeddingRepoTest extends SQLiteTestSupport {

    @Test
    void upsertQueryBatchAndDeleteVectors() {
        basicInfoRepo.insertIgnoreAll(List.of(
                image("emb-1", ImageStatus.DONE),
                image("emb-2", ImageStatus.DONE),
                image("emb-3", ImageStatus.NEED_UPDATE)));

        float[] v1 = new float[]{0.1f, -0.2f, 0.3f, 0.4f};
        float[] v1Updated = new float[]{0.9f, 0.8f, -0.7f, 0.6f};
        float[] v2 = new float[]{0.0f, 1.0f, 0.0f, -1.0f};

        embeddingRepo.upsert("emb-1", v1);
        assertTrue(embeddingRepo.exists("emb-1"));
        assertFalse(embeddingRepo.exists("emb-3"));
        assertArrayEquals(v1, embeddingRepo.findByImageHash("emb-1").orElseThrow(), 0.0f);

        // 更新既有向量（ON CONFLICT DO UPDATE）並批次新增另一筆
        embeddingRepo.upsertAll(Map.of(
                "emb-1", v1Updated,
                "emb-2", v2));

        assertArrayEquals(v1Updated, embeddingRepo.findByImageHash("emb-1").orElseThrow(), 0.0f);
        assertArrayEquals(v2, embeddingRepo.findByImageHash("emb-2").orElseThrow(), 0.0f);
        assertEquals(Optional.empty(), embeddingRepo.findByImageHash("emb-3"));

        // 批次查詢：缺快取向量之 emb-3 不會出現在結果 Map（供階段三偵測降級）
        Map<String, float[]> batch = embeddingRepo.findByImageHashes(List.of("emb-1", "emb-2", "emb-3", "emb-1"));
        assertEquals(2, batch.size());
        assertArrayEquals(v1Updated, batch.get("emb-1"), 0.0f);
        assertArrayEquals(v2, batch.get("emb-2"), 0.0f);
        assertFalse(batch.containsKey("emb-3"));

        // 單筆與批次刪除
        assertTrue(embeddingRepo.deleteByImageHash("emb-1"));
        assertFalse(embeddingRepo.deleteByImageHash("emb-1"));
        assertFalse(embeddingRepo.exists("emb-1"));

        assertEquals(1, embeddingRepo.deleteByImageHashes(List.of("emb-2", "emb-3")));
        assertTrue(embeddingRepo.findByImageHashes(List.of("emb-1", "emb-2", "emb-3")).isEmpty());
    }
}

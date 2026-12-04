package com.hashloom.repository;

import com.hashloom.model.TagInfo;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 TagDefRepo：新增（去首尾空白、COLLATE NOCASE 唯一性）、查詢全部、
 * 查詢 TextVector IS NULL 與回寫 TextVector。
 */
class TagDefRepoTest extends SQLiteTestSupport {

    @Test
    void insertTrimsTagNameAndEnforcesCaseInsensitiveUniqueness() {
        assertTrue(tagDefRepo.isEmpty());

        TagInfo first = tagDefRepo.insertTag("  Anime Girl  ", true).orElseThrow();
        assertEquals("Anime Girl", first.getTagName());
        assertTrue(first.isDefault());
        assertFalse(tagDefRepo.isEmpty());

        // 僅大小寫與前後空白不同 -> 視為重複，略過新增
        assertTrue(tagDefRepo.insertTag("anime girl", false).isEmpty());
        assertTrue(tagDefRepo.insertTag("  ANIME GIRL ", false).isEmpty());

        // 查詢亦不分大小寫且去首尾空白
        Optional<TagInfo> found = tagDefRepo.findByName("  aNiMe GiRl  ");
        assertTrue(found.isPresent());
        assertEquals(first.getTagId(), found.get().getTagId());
        assertEquals("Anime Girl", found.get().getTagName());
        assertTrue(tagDefRepo.existsByName("ANIME GIRL"));

        // 空字串與純空白應拒絕
        assertThrows(IllegalArgumentException.class, () -> tagDefRepo.insertTag("", false));
        assertThrows(IllegalArgumentException.class, () -> tagDefRepo.insertTag("   \t\n ", false));
        assertThrows(IllegalArgumentException.class, () -> tagDefRepo.insertTag(null, false));
    }

    @Test
    void queryMissingTextVectorsAndWriteBackVectorBlob() {
        TagInfo t1 = tagDefRepo.insertTag("海灘", true).orElseThrow();
        TagInfo t2 = tagDefRepo.insertTag("泳裝", false).orElseThrow();
        TagInfo t3 = tagDefRepo.insertTag("夜景", false).orElseThrow();

        assertEquals(List.of(t1, t2, t3), tagDefRepo.findAll());
        assertTrue(tagDefRepo.hasTagsWithoutTextVector());
        assertEquals(List.of(t1, t2, t3), tagDefRepo.findWithoutTextVector());
        assertTrue(tagDefRepo.findAllTextVectors().isEmpty());

        // 回寫其中兩個標籤之文字向量
        float[] vec1 = new float[]{0.25f, -0.5f, 0.75f, 1.0f};
        float[] vec3 = new float[]{-0.1f, 0.2f, -0.3f, 0.4f};
        assertTrue(tagDefRepo.updateTextVector(t1.getTagId(), vec1));
        assertTrue(tagDefRepo.updateTextVector(t3.getTagId(), vec3));
        assertFalse(tagDefRepo.updateTextVector(99999, vec1));

        // 僅剩 t2 為 TextVector IS NULL
        assertTrue(tagDefRepo.hasTagsWithoutTextVector());
        assertEquals(List.of(t2), tagDefRepo.findWithoutTextVector());

        Map<Integer, float[]> vectors = tagDefRepo.findAllTextVectors();
        assertEquals(2, vectors.size());
        assertArrayEquals(vec1, vectors.get(t1.getTagId()), 0.0f);
        assertArrayEquals(vec3, vectors.get(t3.getTagId()), 0.0f);

        // 補寫最後一個後即無空向量標籤
        assertTrue(tagDefRepo.updateTextVector(t2.getTagId(), new float[]{0.0f, 1.0f, 0.0f, 0.0f}));
        assertFalse(tagDefRepo.hasTagsWithoutTextVector());
        assertTrue(tagDefRepo.findWithoutTextVector().isEmpty());
    }
}

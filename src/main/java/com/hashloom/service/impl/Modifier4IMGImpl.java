package com.hashloom.service.impl;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageTagInfo;
import com.hashloom.model.TagInfo;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.ImageTagRepo;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.repository.TagDefRepo;
import com.hashloom.service.Modifier4IMG;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Modifier4IMG 服務正式實作（階段 4-1，取代 MockModifier4IMG）。
 *
 * <p>嚴格對齊 architecture.md 1.2、2.4、3.2.2 與 PRD 單圖操作規範：
 * <ul>
 *   <li>非破壞性儲存：僅讀寫 SQLite 索引資料表，絕不修改使用者硬碟中之原始圖檔。</li>
 *   <li>{@link #getImageInfo(String)}：透過 {@link BasicInfoRepo} 讀取單張圖片基本資訊。</li>
 *   <li>{@link #getTagsForImage(String)}：合併 {@link TagDefRepo} 全部全域標籤與 {@link ImageTagRepo}
 *       單圖關聯紀錄（尚未建立關聯之標籤預設為 {@code isMatch = false, isManual = false}）。</li>
 *   <li>{@link #updateManualTag(String, int, boolean)} 與 {@link #updateManualTags(String, Map)}：
 *       以 {@code IsManual = 1} 寫入／覆寫 {@link ImageTagRepo}，確保不受後續背景推論覆蓋。</li>
 * </ul>
 */
public class Modifier4IMGImpl implements Modifier4IMG {

    private final BasicInfoRepo basicInfoRepo;
    private final TagDefRepo tagDefRepo;
    private final ImageTagRepo imageTagRepo;

    public Modifier4IMGImpl(SQLiteConnection sqliteConnection) {
        this(
                new BasicInfoRepo(Objects.requireNonNull(sqliteConnection, "sqliteConnection must not be null")),
                new TagDefRepo(sqliteConnection),
                new ImageTagRepo(sqliteConnection));
    }

    public Modifier4IMGImpl(
            BasicInfoRepo basicInfoRepo,
            TagDefRepo tagDefRepo,
            ImageTagRepo imageTagRepo) {
        this.basicInfoRepo = Objects.requireNonNull(basicInfoRepo, "basicInfoRepo must not be null");
        this.tagDefRepo = Objects.requireNonNull(tagDefRepo, "tagDefRepo must not be null");
        this.imageTagRepo = Objects.requireNonNull(imageTagRepo, "imageTagRepo must not be null");
    }

    public Modifier4IMGImpl(
            TagDefRepo tagDefRepo,
            ImageTagRepo imageTagRepo,
            BasicInfoRepo basicInfoRepo) {
        this(basicInfoRepo, tagDefRepo, imageTagRepo);
    }

    @Override
    public Optional<ImageInfo> getImageInfo(String imageHash) {
        String normalizedHash = normalizeHashOrNull(imageHash);
        if (normalizedHash == null) {
            return Optional.empty();
        }
        return basicInfoRepo.findByImageHash(normalizedHash);
    }

    @Override
    public List<ImageTagInfo> getTagsForImage(String imageHash) {
        String normalizedHash = normalizeHashOrNull(imageHash);
        if (normalizedHash == null || basicInfoRepo.findByImageHash(normalizedHash).isEmpty()) {
            return List.of();
        }

        List<TagInfo> allTags = tagDefRepo.findAll();
        if (allTags.isEmpty()) {
            return List.of();
        }

        List<ImageTagInfo> assignedList = imageTagRepo.findByImageHash(normalizedHash);
        Map<Integer, ImageTagInfo> assignedByTagId = new HashMap<>(assignedList.size());
        for (ImageTagInfo info : assignedList) {
            assignedByTagId.put(info.getTagId(), info);
        }

        List<ImageTagInfo> result = new ArrayList<>(allTags.size());
        for (TagInfo tag : allTags) {
            ImageTagInfo existing = assignedByTagId.get(tag.getTagId());
            if (existing != null) {
                result.add(new ImageTagInfo(
                        normalizedHash,
                        tag.getTagId(),
                        tag.getTagName(),
                        existing.isMatch(),
                        existing.isManual()));
            } else {
                result.add(new ImageTagInfo(
                        normalizedHash,
                        tag.getTagId(),
                        tag.getTagName(),
                        false,
                        false));
            }
        }
        return Collections.unmodifiableList(result);
    }

    @Override
    public void updateManualTag(String imageHash, int tagId, boolean isMatch) {
        String normalizedHash = normalizeHashOrNull(imageHash);
        if (normalizedHash == null || basicInfoRepo.findByImageHash(normalizedHash).isEmpty()) {
            return;
        }
        if (!loadValidTagIds().contains(tagId)) {
            return;
        }
        imageTagRepo.updateManual(normalizedHash, tagId, isMatch);
    }

    @Override
    public void updateManualTags(String imageHash, Map<Integer, Boolean> tagMatchUpdates) {
        String normalizedHash = normalizeHashOrNull(imageHash);
        if (normalizedHash == null || tagMatchUpdates == null || tagMatchUpdates.isEmpty()) {
            return;
        }
        if (basicInfoRepo.findByImageHash(normalizedHash).isEmpty()) {
            return;
        }

        Set<Integer> validTagIds = loadValidTagIds();
        if (validTagIds.isEmpty()) {
            return;
        }

        Map<Integer, Boolean> sanitizedUpdates = new LinkedHashMap<>();
        for (Map.Entry<Integer, Boolean> entry : tagMatchUpdates.entrySet()) {
            Integer tagId = entry.getKey();
            Boolean isMatch = entry.getValue();
            if (tagId != null && isMatch != null && validTagIds.contains(tagId)) {
                sanitizedUpdates.put(tagId, isMatch);
            }
        }
        if (!sanitizedUpdates.isEmpty()) {
            imageTagRepo.updateManualAll(normalizedHash, sanitizedUpdates);
        }
    }

    private Set<Integer> loadValidTagIds() {
        List<TagInfo> tags = tagDefRepo.findAll();
        Set<Integer> ids = new HashSet<>(tags.size());
        for (TagInfo tag : tags) {
            ids.add(tag.getTagId());
        }
        return ids;
    }

    private static String normalizeHashOrNull(String imageHash) {
        if (imageHash == null) {
            return null;
        }
        String stripped = imageHash.strip();
        return stripped.isEmpty() ? null : stripped;
    }
}

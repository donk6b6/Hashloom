package com.hashloom.service.impl;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.SearchCondition;
import com.hashloom.model.SearchQuery;
import com.hashloom.model.TagInfo;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.ImageTagRepo;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.repository.TagDefRepo;
import com.hashloom.service.Search;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Search 服務正式實作（階段 4-1，取代 MockSearch）。
 *
 * <p>嚴格對齊 architecture.md 1.2、1.4 #1、2.1、2.4、3.2.2 與 PRD [cite1]：
 * <ul>
 *   <li>{@link #getAllTags()}：透過 {@link TagDefRepo#findAll()} 讀取全域標籤清單供篩選介面勾選。</li>
 *   <li>{@link #searchDoneImages(SearchQuery)}：聯合 {@link ImageTagRepo}（{@code IsMatch = 1}）與
 *       {@link BasicInfoRepo}（嚴格限定 {@code Status = 'done'}），支援多組 {@link SearchCondition}
 *       之「組內 AND、組間 OR」組合查詢並自動去重，達成邊算邊用體驗。</li>
 * </ul>
 */
public class SearchImpl implements Search {

    /** 對齊 Repository 層單次 IN 子句參數上限（500），確保大量條件或大量命中時維持單批排序與安全參數綁定。 */
    private static final int MAX_IN_CLAUSE_SIZE = 500;

    private final TagDefRepo tagDefRepo;
    private final ImageTagRepo imageTagRepo;
    private final BasicInfoRepo basicInfoRepo;

    public SearchImpl(SQLiteConnection sqliteConnection) {
        this(
                new TagDefRepo(Objects.requireNonNull(sqliteConnection, "sqliteConnection must not be null")),
                new ImageTagRepo(sqliteConnection),
                new BasicInfoRepo(sqliteConnection));
    }

    public SearchImpl(
            TagDefRepo tagDefRepo,
            ImageTagRepo imageTagRepo,
            BasicInfoRepo basicInfoRepo) {
        this.tagDefRepo = Objects.requireNonNull(tagDefRepo, "tagDefRepo must not be null");
        this.imageTagRepo = Objects.requireNonNull(imageTagRepo, "imageTagRepo must not be null");
        this.basicInfoRepo = Objects.requireNonNull(basicInfoRepo, "basicInfoRepo must not be null");
    }

    public SearchImpl(
            BasicInfoRepo basicInfoRepo,
            TagDefRepo tagDefRepo,
            ImageTagRepo imageTagRepo) {
        this(tagDefRepo, imageTagRepo, basicInfoRepo);
    }

    @Override
    public List<TagInfo> getAllTags() {
        return List.copyOf(tagDefRepo.findAll());
    }

    @Override
    public List<ImageInfo> searchDoneImages(SearchQuery query) {
        if (query == null || query.isEmpty()) {
            return List.copyOf(basicInfoRepo.findByStatus(ImageStatus.DONE));
        }

        Set<String> unionMatchedHashes = new LinkedHashSet<>();
        Set<Set<Integer>> evaluatedConditionSets = new HashSet<>();

        for (SearchCondition condition : query.getConditions()) {
            if (condition == null || condition.isEmpty()) {
                continue;
            }
            List<Integer> tagIds = condition.getTagIds();
            Set<Integer> conditionKey = Set.copyOf(tagIds);
            if (!evaluatedConditionSets.add(conditionKey)) {
                continue;
            }
            unionMatchedHashes.addAll(findHashesMatchingAllTags(tagIds));
        }

        if (unionMatchedHashes.isEmpty()) {
            return List.of();
        }

        List<ImageInfo> matchedDoneImages = new ArrayList<>();
        if (unionMatchedHashes.size() <= MAX_IN_CLAUSE_SIZE) {
            for (ImageInfo candidate : basicInfoRepo.findByImageHashes(unionMatchedHashes)) {
                if (candidate.getStatus() == ImageStatus.DONE) {
                    matchedDoneImages.add(candidate);
                }
            }
        } else {
            for (ImageInfo doneImage : basicInfoRepo.findByStatus(ImageStatus.DONE)) {
                if (unionMatchedHashes.contains(doneImage.getImageHash())) {
                    matchedDoneImages.add(doneImage);
                }
            }
        }
        return Collections.unmodifiableList(matchedDoneImages);
    }

    private Set<String> findHashesMatchingAllTags(List<Integer> tagIds) {
        if (tagIds.size() <= MAX_IN_CLAUSE_SIZE) {
            return imageTagRepo.findImageHashesMatchingAll(tagIds);
        }

        Set<String> intersection = null;
        for (int start = 0; start < tagIds.size(); start += MAX_IN_CLAUSE_SIZE) {
            List<Integer> chunk = tagIds.subList(start, Math.min(tagIds.size(), start + MAX_IN_CLAUSE_SIZE));
            Set<String> chunkMatches = imageTagRepo.findImageHashesMatchingAll(chunk);
            if (chunkMatches.isEmpty()) {
                return Set.of();
            }
            if (intersection == null) {
                intersection = new LinkedHashSet<>(chunkMatches);
            } else {
                intersection.retainAll(chunkMatches);
                if (intersection.isEmpty()) {
                    return Set.of();
                }
            }
        }
        return intersection == null ? Set.of() : intersection;
    }
}

package com.hashloom.service.impl;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.SearchCondition;
import com.hashloom.model.SearchQuery;
import com.hashloom.model.TagInfo;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.ImageTagMatch;
import com.hashloom.repository.ImageTagRepo;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.repository.TagDefRepo;
import com.hashloom.service.Search;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 SearchImpl（搭配真實 SQLite TagDefRepo、ImageTagRepo 與 BasicInfoRepo）：
 * - 嚴格限定 Status = 'done' 且 IsMatch = 1（排除 not yet、need update 與 IsMatch = 0）
 * - 支援多組 SearchCondition 之「組內 AND、組間 OR」組合查詢與去重（PRD [cite1]）
 * - AC-B6 1,000 張已算完圖片條件篩選效能 < 1 秒（含 >500 筆大量命中路徑）
 */
class SearchImplTest {

    @TempDir
    Path tempDir;

    private TagDefRepo tagDefRepo;
    private ImageTagRepo imageTagRepo;
    private BasicInfoRepo basicInfoRepo;
    private Search search;

    @BeforeEach
    void setUp() {
        SQLiteConnection connection = SQLiteConnection.inDirectory(tempDir.resolve("appdata"));
        connection.initialize();
        tagDefRepo = new TagDefRepo(connection);
        imageTagRepo = new ImageTagRepo(connection);
        basicInfoRepo = new BasicInfoRepo(connection);
        search = new SearchImpl(tagDefRepo, imageTagRepo, basicInfoRepo);
    }

    @Test
    void searchDoneImages_strictlyFiltersDoneAndIsMatchOne_andSupportsCite1AndOrCombinations() {
        TagInfo girl = tagDefRepo.insertTag("少女", true).orElseThrow();
        TagInfo beach = tagDefRepo.insertTag("海灘", true).orElseThrow();
        TagInfo swimsuit = tagDefRepo.insertTag("泳裝", true).orElseThrow();
        TagInfo night = tagDefRepo.insertTag("夜景", true).orElseThrow();
        assertEquals(List.of(girl, beach, swimsuit, night), search.getAllTags());

        // 建立 6 張不同狀態與標籤組合之圖片：
        // img1 (DONE): 少女 + 海灘
        // img2 (DONE): 少女 + 泳裝
        // img3 (DONE): 少女 + 海灘 + 泳裝（同時符合兩組 OR 條件，結果不可重複）
        // img4 (DONE): 少女=1, 海灘=0, 泳裝=0, 夜景=1（不符合海灘或泳裝）
        // img5 (NOT_YET): 雖手動標記 少女 + 海灘，但狀態為 not yet -> 必須排除
        // img6 (NEED_UPDATE): 雖舊紀錄有 少女 + 泳裝，但狀態為 need update -> 必須排除
        basicInfoRepo.insertIgnoreAll(List.of(
                image("img-1", ImageStatus.DONE),
                image("img-2", ImageStatus.DONE),
                image("img-3", ImageStatus.DONE),
                image("img-4", ImageStatus.DONE),
                image("img-5-notyet", ImageStatus.NOT_YET),
                image("img-6-needupdate", ImageStatus.NEED_UPDATE)));

        imageTagRepo.upsertBackgroundBatch(List.of(
                new ImageTagMatch("img-1", girl.getTagId(), true),
                new ImageTagMatch("img-1", beach.getTagId(), true),
                new ImageTagMatch("img-1", swimsuit.getTagId(), false),

                new ImageTagMatch("img-2", girl.getTagId(), true),
                new ImageTagMatch("img-2", beach.getTagId(), false),
                new ImageTagMatch("img-2", swimsuit.getTagId(), true),

                new ImageTagMatch("img-3", girl.getTagId(), true),
                new ImageTagMatch("img-3", beach.getTagId(), true),
                new ImageTagMatch("img-3", swimsuit.getTagId(), true),

                new ImageTagMatch("img-4", girl.getTagId(), true),
                new ImageTagMatch("img-4", beach.getTagId(), false),
                new ImageTagMatch("img-4", swimsuit.getTagId(), false),
                new ImageTagMatch("img-4", night.getTagId(), true),

                new ImageTagMatch("img-6-needupdate", girl.getTagId(), true),
                new ImageTagMatch("img-6-needupdate", swimsuit.getTagId(), true)));

        // 對 not yet 圖片寫入手動標記，驗證 Search 仍嚴格限定 Status = 'done'
        imageTagRepo.updateManual("img-5-notyet", girl.getTagId(), true);
        imageTagRepo.updateManual("img-5-notyet", beach.getTagId(), true);

        // 1. 空查詢或 null 查詢：回傳全部 Status = 'done' 圖片（排除 not yet 與 need update）
        assertEquals(
                List.of("img-1", "img-2", "img-3", "img-4"),
                hashesOf(search.searchDoneImages(null)));
        assertEquals(
                List.of("img-1", "img-2", "img-3", "img-4"),
                hashesOf(search.searchDoneImages(SearchQuery.empty())));

        // 2. PRD [cite1]：(少女 AND 泳裝) OR (少女 AND 海灘) -> 應命中 img-1、img-2、img-3（去重且維持 rowid 順序）
        SearchQuery cite1Query = new SearchQuery(List.of(
                new SearchCondition(List.of(girl.getTagId(), swimsuit.getTagId())),
                new SearchCondition(List.of(girl.getTagId(), beach.getTagId()))));
        assertEquals(
                List.of("img-1", "img-2", "img-3"),
                hashesOf(search.searchDoneImages(cite1Query)));

        // 3. 三標籤 AND：(少女 AND 海灘 AND 泳裝) -> 僅 img-3
        SearchQuery tripleAnd = new SearchQuery(List.of(
                new SearchCondition(List.of(girl.getTagId(), beach.getTagId(), swimsuit.getTagId()))));
        assertEquals(List.of("img-3"), hashesOf(search.searchDoneImages(tripleAnd)));

        // 4. 其中一組包含不存在之 TagId，另一組有效：(少女 AND 99999) OR (夜景) -> 命中 img-4
        SearchQuery partialUnknownOr = new SearchQuery(List.of(
                new SearchCondition(List.of(girl.getTagId(), 99999)),
                new SearchCondition(List.of(night.getTagId()))));
        assertEquals(List.of("img-4"), hashesOf(search.searchDoneImages(partialUnknownOr)));

        // 5. 無任何符合之條件 -> 空清單
        SearchQuery noMatch = new SearchQuery(List.of(
                new SearchCondition(List.of(beach.getTagId(), night.getTagId()))));
        assertTrue(search.searchDoneImages(noMatch).isEmpty());
    }

    @Test
    void acB6_performance_1000DoneImagesWith200MatchesAndLargeResultSetOver500() {
        TagInfo girl = tagDefRepo.insertTag("少女", true).orElseThrow();
        TagInfo beach = tagDefRepo.insertTag("海灘", true).orElseThrow();
        TagInfo common = tagDefRepo.insertTag("插畫", false).orElseThrow();

        List<ImageInfo> images = new ArrayList<>(1100);
        List<ImageTagMatch> matches = new ArrayList<>(3300);

        for (int i = 1; i <= 1000; i++) {
            String hash = String.format("done-hash-%04d", i);
            images.add(image(hash, ImageStatus.DONE));

            boolean isBeachGirl = i <= 200;
            boolean isCommon = i <= 650; // 超過 500 筆以驗證大結果集路徑
            matches.add(new ImageTagMatch(hash, girl.getTagId(), isBeachGirl || (i % 2 == 0)));
            matches.add(new ImageTagMatch(hash, beach.getTagId(), isBeachGirl));
            matches.add(new ImageTagMatch(hash, common.getTagId(), isCommon));
        }
        // 額外加入 100 張尚未完成（not yet）圖片，確保邊算邊用不混入未完成紀錄
        for (int i = 1; i <= 100; i++) {
            images.add(image(String.format("notyet-hash-%04d", i), ImageStatus.NOT_YET));
        }

        basicInfoRepo.insertIgnoreAll(images);
        imageTagRepo.upsertBackgroundBatch(matches);

        // AC-B6：1,000 張 done 圖片中篩選 200 張 (少女 AND 海灘)，必須於 1 秒內完成
        SearchQuery acB6Query = new SearchQuery(List.of(
                new SearchCondition(List.of(girl.getTagId(), beach.getTagId()))));
        long startNanos = System.nanoTime();
        List<ImageInfo> matched200 = search.searchDoneImages(acB6Query);
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertEquals(200, matched200.size());
        assertEquals("done-hash-0001", matched200.get(0).getImageHash());
        assertEquals("done-hash-0200", matched200.get(199).getImageHash());
        assertTrue(elapsedMillis < 1000L, "AC-B6 要求 1,000 張圖片條件篩選於 1 秒內完成，實際耗時: " + elapsedMillis + " ms");

        // 驗證超過 500 筆命中時仍維持正確數量與插入順序
        SearchQuery largeQuery = new SearchQuery(List.of(
                new SearchCondition(List.of(common.getTagId()))));
        List<ImageInfo> matched650 = search.searchDoneImages(largeQuery);
        assertEquals(650, matched650.size());
        assertEquals("done-hash-0001", matched650.get(0).getImageHash());
        assertEquals("done-hash-0650", matched650.get(649).getImageHash());
    }

    private static List<String> hashesOf(List<ImageInfo> images) {
        return images.stream().map(ImageInfo::getImageHash).toList();
    }

    private static ImageInfo image(String hash, ImageStatus status) {
        return new ImageInfo(
                hash,
                null,
                null,
                "C:\\Gallery\\" + hash + ".jpg",
                LocalDateTime.of(2026, 5, 1, 9, 0),
                1080,
                1920,
                status);
    }
}

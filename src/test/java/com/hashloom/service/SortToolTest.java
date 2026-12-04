package com.hashloom.service;

import com.hashloom.model.DisplayTile;
import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.SortMode;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 SortTool 四種排序與排版計算邏輯及空清單／異常尺寸邊界防呆。
 */
class SortToolTest {

    private final SortTool sortTool = new SortTool();

    @Test
    void sort_supportsAllFourModesDeterministically() {
        ImageInfo tallOld = image("h-tall", LocalDateTime.of(2025, 1, 10, 10, 0), 2000, 1000);   // ratio 0.5
        ImageInfo squareMid = image("h-sq", LocalDateTime.of(2025, 5, 10, 10, 0), 1000, 1000);   // ratio 1.0
        ImageInfo wideNew = image("h-wide", LocalDateTime.of(2026, 2, 10, 10, 0), 1000, 2000);   // ratio 2.0

        List<ImageInfo> input = List.of(squareMid, tallOld, wideNew);

        assertEquals(
                List.of("h-wide", "h-sq", "h-tall"),
                sortTool.sort(input, SortMode.DATE_DESC).stream().map(ImageInfo::getImageHash).toList());

        assertEquals(
                List.of("h-tall", "h-sq", "h-wide"),
                sortTool.sort(input, SortMode.DATE_ASC).stream().map(ImageInfo::getImageHash).toList());

        assertEquals(
                List.of("h-tall", "h-sq", "h-wide"),
                sortTool.sort(input, SortMode.EQUAL_WIDTH).stream().map(ImageInfo::getImageHash).toList());

        assertEquals(
                List.of("h-wide", "h-sq", "h-tall"),
                sortTool.sort(input, SortMode.EQUAL_HEIGHT).stream().map(ImageInfo::getImageHash).toList());
    }

    @Test
    void calculateLayout_honorsEqualWidthEqualHeightDateAndViewportReflow() {
        ImageInfo tall = image("h1", LocalDateTime.of(2026, 1, 1, 0, 0), 1600, 800);   // ratio 0.5
        ImageInfo square = image("h2", LocalDateTime.of(2026, 1, 2, 0, 0), 1000, 1000); // ratio 1.0
        ImageInfo wide = image("h3", LocalDateTime.of(2026, 1, 3, 0, 0), 900, 1800);   // ratio 2.0
        ImageInfo extra = image("h4", LocalDateTime.of(2026, 1, 4, 0, 0), 1200, 1200); // ratio 1.0
        List<ImageInfo> images = List.of(tall, square, wide, extra);

        // 1. 等寬模式：每張寬度完全一致，高度隨寬高比變化（窄高圖較高、寬圖較矮）
        List<DisplayTile> eqWidth = sortTool.calculateLayout(images, SortMode.EQUAL_WIDTH, 1000.0, 16.0);
        assertEquals(4, eqWidth.size());
        double expectedWidth = eqWidth.get(0).getDisplayWidth();
        for (DisplayTile tile : eqWidth) {
            assertEquals(expectedWidth, tile.getDisplayWidth(), 0.001);
            assertTrue(tile.getDisplayHeight() >= SortTool.MIN_TILE_HEIGHT);
            assertTrue(tile.getDisplayHeight() <= SortTool.MAX_TILE_HEIGHT);
        }
        assertTrue(eqWidth.get(0).getDisplayHeight() > eqWidth.get(2).getDisplayHeight());

        // 2. 等高模式：每張高度完全一致，寬度隨寬高比變化並於超寬時自動換行
        List<DisplayTile> eqHeight = sortTool.calculateLayout(images, SortMode.EQUAL_HEIGHT, 600.0, 16.0);
        assertEquals(4, eqHeight.size());
        for (DisplayTile tile : eqHeight) {
            assertEquals(SortTool.TARGET_ROW_HEIGHT, tile.getDisplayHeight(), 0.001);
            assertTrue(tile.getDisplayWidth() > 0.0 && tile.getDisplayWidth() <= 600.0);
        }
        assertTrue(eqHeight.get(2).getDisplayWidth() > eqHeight.get(0).getDisplayWidth());
        assertTrue(eqHeight.stream().mapToInt(DisplayTile::getRowIndex).max().orElse(0) >= 1,
                "窄視窗下等高排版應正確換行");

        // 3. 日期模式：均勻網格，且視窗縮小時列數增加（響應式重排）
        List<DisplayTile> wideViewport = sortTool.calculateLayout(images, SortMode.DATE_DESC, 1100.0, 16.0);
        List<DisplayTile> narrowViewport = sortTool.calculateLayout(images, SortMode.DATE_DESC, 480.0, 16.0);
        for (DisplayTile tile : wideViewport) {
            assertEquals(SortTool.DATE_TILE_HEIGHT, tile.getDisplayHeight(), 0.001);
        }
        int wideMaxRow = wideViewport.stream().mapToInt(DisplayTile::getRowIndex).max().orElse(0);
        int narrowMaxRow = narrowViewport.stream().mapToInt(DisplayTile::getRowIndex).max().orElse(0);
        assertTrue(narrowMaxRow > wideMaxRow, "視窗變窄時應重新排版為更多列");
    }

    @Test
    void edgeCases_emptyListsNullsAndAbnormalDimensionsNeverThrowOrProduceNaN() {
        assertTrue(sortTool.sort(null, SortMode.DATE_DESC).isEmpty());
        assertTrue(sortTool.sort(List.of(), SortMode.EQUAL_WIDTH).isEmpty());
        assertTrue(sortTool.calculateLayout(null, SortMode.EQUAL_HEIGHT, 1000.0, 12.0).isEmpty());
        assertTrue(sortTool.calculateLayout(List.of(), SortMode.DATE_ASC, 1000.0, 12.0).isEmpty());

        assertEquals(SortTool.DEFAULT_ASPECT_RATIO, sortTool.calculateAspectRatio(null), 0.0001);

        ImageInfo zeroBoth = image("h-zero", null, 0, 0);
        ImageInfo zeroHeight = image("h-zh", LocalDateTime.of(2026, 1, 1, 0, 0), 0, 800);
        ImageInfo zeroWidth = image("h-zw", LocalDateTime.of(2026, 1, 2, 0, 0), 600, 0);
        ImageInfo negativeDims = image("h-neg", LocalDateTime.of(2026, 1, 3, 0, 0), -100, -50);
        ImageInfo extremeWide = image("h-ext", LocalDateTime.of(2026, 1, 4, 0, 0), 1, 10000);

        List<ImageInfo> dirty = Arrays.asList(zeroBoth, null, zeroHeight, zeroWidth, negativeDims, extremeWide);

        assertEquals(SortTool.DEFAULT_ASPECT_RATIO, sortTool.calculateAspectRatio(zeroBoth), 0.0001);
        assertEquals(SortTool.DEFAULT_ASPECT_RATIO, sortTool.calculateAspectRatio(zeroHeight), 0.0001);
        assertEquals(SortTool.DEFAULT_ASPECT_RATIO, sortTool.calculateAspectRatio(zeroWidth), 0.0001);
        assertEquals(SortTool.DEFAULT_ASPECT_RATIO, sortTool.calculateAspectRatio(negativeDims), 0.0001);

        for (SortMode mode : SortMode.values()) {
            List<ImageInfo> sorted = sortTool.sort(dirty, mode);
            assertEquals(5, sorted.size());

            List<DisplayTile> tiles = sortTool.calculateLayout(sorted, mode, Double.NaN, -10.0);
            assertEquals(5, tiles.size());
            for (DisplayTile tile : tiles) {
                assertTrue(Double.isFinite(tile.getDisplayWidth()) && tile.getDisplayWidth() > 0.0);
                assertTrue(Double.isFinite(tile.getDisplayHeight()) && tile.getDisplayHeight() > 0.0);
                assertTrue(tile.getRowIndex() >= 0 && tile.getColumnIndex() >= 0);
            }
        }
    }

    private static ImageInfo image(String hash, LocalDateTime dateCreate, int length, int width) {
        return new ImageInfo(hash, "C:\\Test\\" + hash + ".png", dateCreate, length, width, ImageStatus.DONE);
    }
}

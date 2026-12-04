package com.hashloom.service.impl;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.SortMode;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.service.Sort;
import com.hashloom.service.SortTool;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Sort 服務正式實作（階段 2-3，取代 MockSort）。
 *
 * <p>對齊 architecture.md 1.2、1.4 #3、2.1 與 3.2.1：
 * <ul>
 *   <li>僅依賴 {@link BasicInfoRepo} 與 {@link SortTool}。</li>
 *   <li>{@link #isLibraryEmpty()} 透過 {@link BasicInfoRepo#isEmpty()} 檢查圖庫是否為空。</li>
 *   <li>{@link #getSortedImages(SortMode)} 查詢全庫全部狀態紀錄（含 {@code not yet}、{@code done}、{@code need update}）
 *       並交由 {@link SortTool} 執行排序。</li>
 *   <li>{@link #getSortedImagesByHashes(Collection, SortMode)} 依指定 ImageHash 集合查詢篩選結果並排序。</li>
 * </ul>
 */
public class SortImpl implements Sort {

    private final BasicInfoRepo basicInfoRepo;
    private final SortTool sortTool;

    public SortImpl(BasicInfoRepo basicInfoRepo, SortTool sortTool) {
        this.basicInfoRepo = Objects.requireNonNull(basicInfoRepo, "basicInfoRepo must not be null");
        this.sortTool = Objects.requireNonNull(sortTool, "sortTool must not be null");
    }

    @Override
    public boolean isLibraryEmpty() {
        return basicInfoRepo.isEmpty();
    }

    @Override
    public List<ImageInfo> getSortedImages(SortMode sortMode) {
        List<ImageInfo> allImages = basicInfoRepo.findAll();
        return sortTool.sort(allImages, sortMode);
    }

    @Override
    public List<ImageInfo> getSortedImagesByHashes(Collection<String> imageHashes, SortMode sortMode) {
        if (imageHashes == null || imageHashes.isEmpty()) {
            return List.of();
        }
        List<ImageInfo> matched = basicInfoRepo.findByImageHashes(imageHashes);
        return sortTool.sort(matched, sortMode);
    }

    @Override
    public List<ImageInfo> sortImages(List<ImageInfo> images, SortMode sortMode) {
        return sortTool.sort(images, sortMode);
    }
}

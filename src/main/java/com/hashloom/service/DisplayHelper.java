package com.hashloom.service;

import com.hashloom.model.DisplayTile;
import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.SortMode;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.image.Image;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * 主畫面縮圖網格、排版計算與非同步縮圖載入輔助介面（對齊 architecture.md 1.2）。
 */
public interface DisplayHelper {

    /**
     * 依排序模式、可視寬度與間距計算各圖片縮圖的排版尺寸與行列位置。
     *
     * @param images        待顯示圖片清單
     * @param sortMode      當前排序模式
     * @param viewportWidth 主畫面可視區寬度（像素）
     * @param spacing       縮圖間距（像素）
     * @return 排版後的縮圖清單
     */
    List<DisplayTile> calculateLayout(
            List<ImageInfo> images,
            SortMode sortMode,
            double viewportWidth,
            double spacing);

    /**
     * 計算單張圖片寬高比（width / length）。
     */
    double calculateAspectRatio(ImageInfo imageInfo);

    /**
     * 非同步載入並縮放指定圖片之縮圖。
     * 若路徑不存在、無法讀取或檔案損毀，必安全回傳 {@link Optional#empty()} 而不得拋出未捕獲例外。
     */
    default CompletableFuture<Optional<Image>> loadThumbnailAsync(
            ImageInfo imageInfo,
            double targetWidth,
            double targetHeight) {
        return CompletableFuture.completedFuture(Optional.empty());
    }

    /**
     * 將縮圖預覽區（{@link StackPane}）綁定至指定 {@link DisplayTile}：
     * 立即顯示佔位圖與狀態角標，並於背景非同步解碼縮放後更新為真實縮圖（失效路徑則切換為錯誤佔位樣式）。
     */
    default void bindThumbnail(StackPane previewArea, DisplayTile tile, boolean systemLoading) {
        if (previewArea == null || tile == null) {
            return;
        }
        ImageInfo info = tile.getImageInfo();
        previewArea.getChildren().clear();
        previewArea.getStyleClass().remove("tile-preview-error");

        boolean isDone = info.getStatus() == ImageStatus.DONE;
        Region centerIcon = new Region();
        centerIcon.getStyleClass().add(isDone ? "icon-image-placeholder" : "icon-spinner-arc");
        previewArea.getChildren().add(centerIcon);

        if (systemLoading && isDone) {
            Label doneBadge = new Label("Done");
            doneBadge.getStyleClass().add("status-badge");
            StackPane.setAlignment(doneBadge, Pos.TOP_RIGHT);
            StackPane.setMargin(doneBadge, new Insets(2.0));
            previewArea.getChildren().add(doneBadge);
        } else if (!isDone) {
            Label pendingBadge = new Label(info.getStatus().getValue());
            pendingBadge.getStyleClass().add("status-badge");
            StackPane.setAlignment(pendingBadge, Pos.TOP_RIGHT);
            StackPane.setMargin(pendingBadge, new Insets(2.0));
            previewArea.getChildren().add(pendingBadge);
        }
    }

    /**
     * 取消／作廢先前尚未回填之非同步縮圖任務（供重排、切換排序或畫面銷毀時呼叫）。
     */
    default void cancelPendingLoads() {
        // Mock 或無狀態實作無須操作
    }

    /**
     * 釋放內部執行緒池與快取資源（於應用程式關閉時呼叫）。
     */
    default void shutdown() {
        // Mock 或無狀態實作無須操作
    }
}

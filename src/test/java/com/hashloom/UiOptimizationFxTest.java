package com.hashloom;

import com.hashloom.service.AITaskScheduler;
import com.hashloom.service.impl.TagUpdateImpl;
import com.hashloom.state.AIStatusState;
import com.hashloom.ui.controller.AddTagController;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.geometry.Bounds;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Labeled;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.stage.Stage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 UI 優化全項需求：
 * 1. 新圖示轉換（doc/icon.ico、hashloom.ico、hashloom.png）與 FXML 介面品牌圖示替換
 * 2. Guidance.fxml 移除「以標籤快速管理並檢索您的本地圖片庫」
 * 3. Empty.fxml 移除「請選擇您要管理的圖片資料夾……」
 * 4. AddTag 匯入精靈固定於 Main 正中央、維持固定長寬比例隨主視窗縮放、不可拖拉，支援標籤滾輪與小視窗外層滾輪
 * 5. 預設全域標籤完整對齊 doc/DefaultTagList.md（共 33 個）
 * 6. 打包描述與工作管理員名稱修正為 "Hashloom"
 * 7. 主視窗開啟預設全螢幕最大化
 */
class UiOptimizationFxTest {

    @TempDir
    Path tempDir;

    @BeforeAll
    static void initFxToolkit() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        try {
            Platform.startup(latch::countDown);
        } catch (IllegalStateException alreadyStarted) {
            latch.countDown();
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS), "JavaFX Toolkit 啟動逾時");
    }

    @Test
    void iconFilesAndAllFxmlBrandIconViewsAreUpdatedWithoutQuestionMarkPlaceholders() throws Exception {
        Path docIco = Paths.get("doc", "icon.ico");
        Path resourceIco = Paths.get("src", "main", "resources", "com", "hashloom", "icons", "hashloom.ico");
        Path resourcePng = Paths.get("src", "main", "resources", "com", "hashloom", "icons", "hashloom.png");

        assertTrue(Files.isRegularFile(docIco) && Files.size(docIco) > 0, "doc/icon.ico 必須已產生");
        assertTrue(Files.isRegularFile(resourceIco) && Files.size(resourceIco) > 0, "hashloom.ico 必須存在且非空");
        assertTrue(Files.isRegularFile(resourcePng) && Files.size(resourcePng) > 0, "hashloom.png 必須存在且非空");

        runOnFxAndWait(() -> {
            Optional<Image> loadedAppIcon = Main.loadApplicationIcon();
            assertTrue(loadedAppIcon.isPresent(), "Main.loadApplicationIcon() 必須成功載入新圖示");
            assertFalse(loadedAppIcon.get().isError());

            for (String fxml : List.of(
                    "/com/hashloom/fxml/Guidance.fxml",
                    "/com/hashloom/fxml/Empty.fxml",
                    "/com/hashloom/fxml/Sorted.fxml",
                    "/com/hashloom/fxml/Setting.fxml")) {
                Parent root = loadRoot(fxml);
                List<Node> iconBoxes = collectByStyleClass(root, "app-icon-box");
                assertFalse(iconBoxes.isEmpty(), fxml + " 應包含品牌圖示容器 .app-icon-box");
                for (Node box : iconBoxes) {
                    List<ImageView> imageViews = collectImageViews(box);
                    assertEquals(1, imageViews.size(), fxml + " 每個 .app-icon-box 必須替換為 ImageView");
                    Image img = imageViews.get(0).getImage();
                    assertNotNull(img, fxml + " 之 ImageView 必須載入有效圖示");
                    assertFalse(img.isError(), fxml + " 之圖示不可解碼錯誤");
                }
                assertTrue(collectByStyleClass(root, "app-icon-text").isEmpty(),
                        fxml + " 不可殘留舊版 '?' 佔位文字標籤");
            }
            return null;
        });
    }

    @Test
    void guidanceAndEmptyViewsRemoveDeprecatedSubtitleTexts() throws Exception {
        runOnFxAndWait(() -> {
            Parent guidanceRoot = loadRoot("/com/hashloom/fxml/Guidance.fxml");
            List<String> guidanceTexts = collectLabeledTexts(guidanceRoot);
            assertTrue(guidanceTexts.contains("歡迎使用 Hashloom"));
            assertTrue(guidanceTexts.stream().noneMatch(t -> t.contains("以標籤快速管理並檢索您的本地圖片庫")),
                    "Guidance 頁面必須刪除『以標籤快速管理並檢索您的本地圖片庫』");

            Parent emptyRoot = loadRoot("/com/hashloom/fxml/Empty.fxml");
            List<String> emptyTexts = collectLabeledTexts(emptyRoot);
            assertTrue(emptyTexts.contains("尚未匯入任何圖片"));
            assertTrue(emptyTexts.stream().noneMatch(t -> t.contains("請選擇您要管理的圖片")),
                    "Empty 頁面必須刪除『請選擇您要管理的圖片……』提示句");
            return null;
        });
    }

    @Test
    void defaultTagListMatchesDocDefaultTagListMdAndPackagingDescriptionsUseHashloom() throws Exception {
        List<String> expectedTags = Files.readAllLines(Paths.get("doc", "DefaultTagList.md"), StandardCharsets.UTF_8)
                .stream()
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .toList();
        assertEquals(33, expectedTags.size());
        assertEquals(expectedTags, TagUpdateImpl.DEFAULT_TAG_NAMES);

        String pomContent = Files.readString(Paths.get("pom.xml"), StandardCharsets.UTF_8);
        String appImageScript = Files.readString(Paths.get("build-app-image.ps1"), StandardCharsets.UTF_8);
        String issScript = Files.readString(Paths.get("hashloom.iss"), StandardCharsets.UTF_8);

        assertFalse(pomContent.contains("Tag-based local image organizer"));
        assertFalse(appImageScript.contains("Tag-based local image organizer"));
        assertFalse(issScript.contains("Tag-based local image organizer"));
        assertTrue(pomContent.contains("<description>Hashloom</description>"));
        assertTrue(appImageScript.contains("\"--description\", \"Hashloom\""));
    }

    @Test
    void addTagOverlayStaysCenteredInMainWithFixedAspectRatio_supportsTagScrollAndSmallWindowOverlayScroll()
            throws Exception {
        Path appData = tempDir.resolve("overlay-appdata");
        AIStatusState state = new AIStatusState();
        AITaskScheduler noopScheduler = new AITaskScheduler() {
            @Override
            public void triggerAsync() {
            }

            @Override
            public boolean isRunning() {
                return false;
            }

            @Override
            public AIStatusState getStatusState() {
                return state;
            }
        };
        ServiceContainer container = ServiceContainer.createInDirectory(appData, noopScheduler, null);
        container.getSettingService().markFirstTimeCompleted();

        AtomicReference<Main> mainRef = new AtomicReference<>();
        try {
            runOnFxAndWait(() -> {
                Stage stage = new Stage();
                Main app = new Main();
                mainRef.set(app);
                app.startWithServices(stage, container, false);
                assertTrue(stage.isMaximized(), "主視窗啟動應預設最大化");

                Scene mainScene = stage.getScene();
                assertNotNull(mainScene);
                StackPane mainRoot = (StackPane) mainScene.getRoot();

                // 開啟 AddTag 覆疊介面（直接進入 Part 2 驗證大量標籤滾輪與縮放）
                app.openAddTagWizard(true);

                Region card = app.getAddTagModalCard();
                ScrollPane outerScroll = app.getAddTagOverlayScrollPane();
                AddTagController controller = app.getActiveAddTagController();
                assertNotNull(card, "AddTag 卡片必須掛載於 Main 內而非獨立視窗");
                assertNotNull(outerScroll);
                assertNotNull(controller);
                assertSame(mainScene, card.getScene(), "AddTag 必須固定於 Main 同一個 Scene 正中間");
                assertFalse(outerScroll.isPannable(), "AddTag 覆疊層不可拖動平移");

                // 1. 大視窗（1600 x 900）與中視窗（1360 x 780）：卡片隨主視窗等比例縮放，嚴格維持 4:3 固定比例
                mainRoot.resize(1600.0, 900.0);
                mainRoot.applyCss();
                mainRoot.layout();
                double largeW = card.getPrefWidth();
                double largeH = card.getPrefHeight();
                assertEquals(Main.ADDTAG_ASPECT_RATIO, largeW / largeH, 1e-4, "大視窗下必須維持固定比例");

                mainRoot.resize(1360.0, 780.0);
                mainRoot.applyCss();
                mainRoot.layout();
                double midW = card.getPrefWidth();
                double midH = card.getPrefHeight();
                assertEquals(Main.ADDTAG_ASPECT_RATIO, midW / midH, 1e-4, "縮放主視窗後必須維持固定比例");
                assertTrue(largeW > midW && largeH > midH, "主視窗放大時 AddTag 應隨之等比放大，縮小時等比縮小");

                // 2. 塞入大量標籤（33 個預設 + 60 個待新增 = 93 個標籤）：內部 ScrollPane 啟動滾輪且卡片不變形
                TextField newTagField = getField(controller, "newTagField", TextField.class);
                ScrollPane tagsScroll = getField(controller, "existingTagsScrollPane", ScrollPane.class);
                FlowPane tagsFlow = getField(controller, "existingTagsFlowPane", FlowPane.class);
                Button addPreviewBtn = findButtonWithText(card, "+ 新增 / Add");
                assertNotNull(addPreviewBtn);

                for (int i = 1; i <= 60; i++) {
                    newTagField.setText("測試爆量標籤_" + i);
                    addPreviewBtn.fire();
                }
                mainRoot.applyCss();
                mainRoot.layout();

                assertEquals(midH, card.getHeight(), 0.5, "塞滿大量標籤時不可撐爆固定比例卡片高度");
                assertTrue(tagsFlow.getHeight() > tagsScroll.getViewportBounds().getHeight(),
                        "標籤超出可視高度時，內部標籤區 ScrollPane 必須可滾動");

                // 3. 極小主視窗（520 x 360）：卡片鎖定最小可讀尺寸（維持 4:3），外層 Google Drive 式滾輪容器大於視窗以提供滾動
                mainRoot.resize(520.0, 360.0);
                mainRoot.applyCss();
                mainRoot.layout();

                assertEquals(Main.ADDTAG_MIN_WIDTH, card.getPrefWidth(), 0.01);
                assertEquals(Main.ADDTAG_ASPECT_RATIO, card.getPrefWidth() / card.getPrefHeight(), 1e-4);
                Region centerCanvas = (Region) outerScroll.getContent();
                assertTrue(centerCanvas.getPrefHeight() > outerScroll.getViewportBounds().getHeight(),
                        "主視窗過小時，外層覆疊 ScrollPane 必須提供垂直滾輪空間");
                assertTrue(centerCanvas.getPrefWidth() > outerScroll.getViewportBounds().getWidth(),
                        "主視窗過窄時，外層覆疊 ScrollPane 必須提供水平滾輪空間");

                // 關閉覆疊層後恢復主視圖互動
                Button cancelBtn = getField(controller, "part2SkipButton", Button.class);
                cancelBtn.fire();
                assertEquals(null, app.getAddTagModalCard());
                return null;
            });
        } finally {
            runOnFxAndWait(() -> {
                if (mainRef.get() != null) {
                    mainRef.get().stop();
                }
                return null;
            });
        }
    }

    @Test
    void addTagOverlayDoesNotOscillateUnderFractionalDpiScalesAndBoundarySizes() throws Exception {
        Path appData = tempDir.resolve("overlay-hidpi-appdata");
        AIStatusState state = new AIStatusState();
        AITaskScheduler noopScheduler = new AITaskScheduler() {
            @Override
            public void triggerAsync() {
            }

            @Override
            public boolean isRunning() {
                return false;
            }

            @Override
            public AIStatusState getStatusState() {
                return state;
            }
        };
        ServiceContainer container = ServiceContainer.createInDirectory(appData, noopScheduler, null);
        container.getSettingService().markFirstTimeCompleted();

        AtomicReference<Main> mainRef = new AtomicReference<>();
        try {
            runOnFxAndWait(() -> {
                Stage stage = new Stage();
                Main app = new Main();
                mainRef.set(app);
                app.startWithServices(stage, container, false);

                Scene mainScene = stage.getScene();
                StackPane mainRoot = (StackPane) mainScene.getRoot();

                app.openAddTagWizard(false);
                ScrollPane outerScroll = app.getAddTagOverlayScrollPane();
                Region card = app.getAddTagModalCard();
                assertNotNull(outerScroll);
                assertNotNull(card);
                assertTrue(outerScroll.isFitToWidth(), "外層覆疊 ScrollPane 應啟用 fitToWidth 以避免 viewportBounds 回寫震盪");
                assertTrue(outerScroll.isFitToHeight(), "外層覆疊 ScrollPane 應啟用 fitToHeight 以避免 viewportBounds 回寫震盪");

                double[] scales = {1.0, 1.25, 1.5, 1.75, 2.0};
                double[][] sizes = {
                        {1280.0, 658.0},
                        {1040.0, 680.0},
                        {1180.0, 760.0},
                        {800.0, 600.0},
                        {691.3333333333334, 658.0},
                        {1280.0, 532.0},
                        {520.0, 360.0}
                };

                for (double scale : scales) {
                    stage.setRenderScaleX(scale);
                    stage.setRenderScaleY(scale);
                    mainRoot.applyCss();

                    for (double[] size : sizes) {
                        double w = size[0];
                        double h = size[1];
                        mainRoot.resize(w, h);
                        mainRoot.layout();
                        mainRoot.layout();

                        Bounds baselineVp = outerScroll.getViewportBounds();
                        Bounds baselineCard = card.localToScene(card.getLayoutBounds());
                        assertEquals(card.getPrefWidth(), baselineCard.getWidth(), 0.5,
                                "scale=" + scale + " size=" + w + "x" + h + " 卡片實際寬度必須鎖定為 4:3 目標寬度");
                        assertEquals(card.getPrefHeight(), baselineCard.getHeight(), 0.5,
                                "scale=" + scale + " size=" + w + "x" + h + " 卡片實際高度必須鎖定為 4:3 目標高度");

                        for (int pass = 0; pass < 6; pass++) {
                            mainRoot.layout();
                            Bounds currentVp = outerScroll.getViewportBounds();
                            Bounds currentCard = card.localToScene(card.getLayoutBounds());
                            assertEquals(baselineVp.getWidth(), currentVp.getWidth(), 1e-6,
                                    "scale=" + scale + " size=" + w + "x" + h + " viewportWidth 不可於連續排版間震盪");
                            assertEquals(baselineVp.getHeight(), currentVp.getHeight(), 1e-6,
                                    "scale=" + scale + " size=" + w + "x" + h + " viewportHeight 不可於連續排版間震盪");
                            assertEquals(baselineCard.getMinX(), currentCard.getMinX(), 1e-6,
                                    "scale=" + scale + " size=" + w + "x" + h + " 卡片 X 座標不可震盪");
                            assertEquals(baselineCard.getMinY(), currentCard.getMinY(), 1e-6,
                                    "scale=" + scale + " size=" + w + "x" + h + " 卡片 Y 座標不可震盪");
                        }

                        if (w >= card.getPrefWidth() + Main.ADDTAG_OVERLAY_MARGIN * 2.0
                                && h >= card.getPrefHeight() + Main.ADDTAG_OVERLAY_MARGIN * 2.0) {
                            double cardCenterX = baselineCard.getMinX() + baselineCard.getWidth() / 2.0;
                            double cardCenterY = baselineCard.getMinY() + baselineCard.getHeight() / 2.0;
                            assertEquals(w / 2.0, cardCenterX, 2.0,
                                    "scale=" + scale + " size=" + w + "x" + h + " 卡片應保持水平置中");
                            assertEquals(h / 2.0, cardCenterY, 2.0,
                                    "scale=" + scale + " size=" + w + "x" + h + " 卡片應保持垂直置中");
                        }
                    }
                }
                return null;
            });
        } finally {
            runOnFxAndWait(() -> {
                if (mainRef.get() != null) {
                    mainRef.get().stop();
                }
                return null;
            });
        }
    }

    private static Parent loadRoot(String fxmlPath) throws Exception {
        URL url = Objects.requireNonNull(UiOptimizationFxTest.class.getResource(fxmlPath), "Missing FXML: " + fxmlPath);
        return new FXMLLoader(url).load();
    }

    private static List<Node> collectByStyleClass(Node root, String styleClass) {
        List<Node> result = new ArrayList<>();
        if (root == null) {
            return result;
        }
        if (root.getStyleClass().contains(styleClass)) {
            result.add(root);
        }
        for (Node child : directChildrenAndProperties(root)) {
            result.addAll(collectByStyleClass(child, styleClass));
        }
        return result;
    }

    private static List<ImageView> collectImageViews(Node root) {
        List<ImageView> result = new ArrayList<>();
        if (root == null) {
            return result;
        }
        if (root instanceof ImageView iv) {
            result.add(iv);
        }
        for (Node child : directChildrenAndProperties(root)) {
            result.addAll(collectImageViews(child));
        }
        return result;
    }

    private static List<String> collectLabeledTexts(Node root) {
        List<String> texts = new ArrayList<>();
        if (root == null) {
            return texts;
        }
        if (root instanceof Labeled labeled && labeled.getText() != null) {
            texts.add(labeled.getText());
        }
        for (Node child : directChildrenAndProperties(root)) {
            texts.addAll(collectLabeledTexts(child));
        }
        return texts;
    }

    private static Button findButtonWithText(Node root, String expectedText) {
        if (root == null) {
            return null;
        }
        if (root instanceof Button btn && expectedText.equals(btn.getText())) {
            return btn;
        }
        for (Node child : directChildrenAndProperties(root)) {
            Button found = findButtonWithText(child, expectedText);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static List<Node> directChildrenAndProperties(Node node) {
        java.util.LinkedHashSet<Node> children = new java.util.LinkedHashSet<>();
        if (node instanceof Parent parent) {
            children.addAll(parent.getChildrenUnmodifiable());
        }
        if (node instanceof Labeled labeled && labeled.getGraphic() != null) {
            children.add(labeled.getGraphic());
        }
        if (node instanceof ScrollPane sp && sp.getContent() != null) {
            children.add(sp.getContent());
        }
        return new ArrayList<>(children);
    }

    private static <T> T getField(Object target, String fieldName, Class<T> fieldType) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        return fieldType.cast(field.get(target));
    }

    private static <T> T runOnFxAndWait(Callable<T> action) throws Exception {
        if (Platform.isFxApplicationThread()) {
            return action.call();
        }
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Platform.runLater(() -> {
            try {
                result.set(action.call());
            } catch (Throwable ex) {
                error.set(ex);
            } finally {
                latch.countDown();
            }
        });
        assertTrue(latch.await(10, TimeUnit.SECONDS), "FX 執行緒等待逾時");
        if (error.get() != null) {
            if (error.get() instanceof Exception ex) {
                throw ex;
            }
            if (error.get() instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(error.get());
        }
        return result.get();
    }
}

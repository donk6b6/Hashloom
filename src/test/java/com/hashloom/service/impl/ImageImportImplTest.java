package com.hashloom.service.impl;

import com.hashloom.model.FolderBinding;
import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.ScanScope;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.ConfigManager;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.service.GetEXIF;
import com.hashloom.service.GetHash;
import com.hashloom.service.HashTool;
import com.hashloom.service.ImageImport;
import com.hashloom.service.TestImageFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 ImageImportImpl（階段 2-2 真實匯入管線）：
 * 掃描計數、副檔名過濾、EXIF/SHA-256 寫入、重複匯入與跨資料夾同 SHA-256 去重保護 done 狀態、
 * 以及 importFolder 與 importFiles 對 ConfigManager 的不同行為。
 */
class ImageImportImplTest {

    @TempDir
    Path tempDir;

    private BasicInfoRepo basicInfoRepo;
    private ConfigManager configManager;
    private GetHash getHash;
    private ImageImport imageImport;

    @BeforeEach
    void setUp() {
        Path appData = tempDir.resolve("appdata");
        SQLiteConnection connection = SQLiteConnection.inDirectory(appData);
        connection.initialize();
        this.basicInfoRepo = new BasicInfoRepo(connection);
        this.configManager = ConfigManager.inDirectory(appData);
        this.getHash = new GetHash(new HashTool());
        this.imageImport = new ImageImportImpl(new GetEXIF(), getHash, basicInfoRepo, configManager);
    }

    @Test
    void countSupportedImages_filtersExtensionsCaseInsensitivelyAndRespectsSubfolderScope() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("gallery"));
        Path sub = Files.createDirectories(root.resolve("nested/deep"));

        // 根目錄：3 張支援格式（混合大小寫）+ 3 個不支援格式
        TestImageFixtures.writeJpeg(root.resolve("a.JPG"), 100, 80, Color.RED);
        TestImageFixtures.writePng(root.resolve("b.PnG"), 120, 90, Color.BLUE);
        TestImageFixtures.writeWebpVp8l(root.resolve("c.webp"), 140, 100);
        Files.writeString(root.resolve("notes.txt"), "ignore");
        Files.writeString(root.resolve("anim.gif"), "GIF89a");
        Files.writeString(root.resolve("bitmap.bmp"), "BM");

        // 子目錄：2 張支援格式（JPEG / JFIF）+ 1 個不支援格式
        TestImageFixtures.writeJpeg(sub.resolve("d.JPEG"), 160, 120, Color.GREEN);
        TestImageFixtures.writeJpeg(sub.resolve("e.JfIf"), 180, 140, Color.YELLOW);
        Files.writeString(sub.resolve("vector.svg"), "<svg/>");

        assertEquals(3, imageImport.countSupportedImages(root.toString(), ScanScope.CURRENT_FOLDER_ONLY));
        assertEquals(3, imageImport.countSupportedImages(root, false));
        assertEquals(5, imageImport.countSupportedImages(root.toString(), ScanScope.INCLUDE_SUBFOLDERS));
        assertEquals(5, imageImport.countSupportedImages(root, true));

        // 空資料夾與不存在路徑皆回傳 0
        Path emptyDir = Files.createDirectories(tempDir.resolve("empty"));
        assertEquals(0, imageImport.countSupportedImages(emptyDir, true));
        assertEquals(0, imageImport.countSupportedImages(tempDir.resolve("does-not-exist"), true));
    }

    @Test
    void importFolder_persistsMetadataAndHash_deduplicatesConfig_andProtectsDoneStatusOnReimportAndCrossFolderDuplicate()
            throws Exception {
        Path folderA = Files.createDirectories(tempDir.resolve("FolderA"));
        Path subA = Files.createDirectories(folderA.resolve("SubA"));
        Path folderB = Files.createDirectories(tempDir.resolve("FolderB"));

        Path img1 = TestImageFixtures.writePng(folderA.resolve("one.png"), 200, 150, Color.MAGENTA);
        Path img2 = TestImageFixtures.writeJpeg(folderA.resolve("two.JPG"), 320, 240, Color.CYAN);
        Path imgSub = TestImageFixtures.writeWebpVp8x(subA.resolve("three.webp"), 400, 300);

        // 1. 首次以「僅當前資料夾」匯入 FolderA -> 寫入 2 筆 not yet，dHash/pHash = null，ConfigManager 新增 1 筆
        List<ImageInfo> firstImport = imageImport.importFolder(folderA, false);
        assertEquals(2, firstImport.size());
        for (ImageInfo info : firstImport) {
            assertEquals(ImageStatus.NOT_YET, info.getStatus());
            assertNull(info.getDHash());
            assertNull(info.getPHash());
            assertTrue(info.getWidth() > 0 && info.getLength() > 0);
        }
        assertEquals(2L, basicInfoRepo.count());
        assertEquals(
                List.of(new FolderBinding(folderA.toRealPath().toString(), ScanScope.CURRENT_FOLDER_ONLY)),
                configManager.getBoundFolders());

        // 模擬背景推論完成：將 img1 與 img2 標記為 Status = done
        String hash1 = getHash.getSha256(img1);
        String hash2 = getHash.getSha256(img2);
        assertTrue(basicInfoRepo.updateStatus(hash1, ImageStatus.DONE));
        assertTrue(basicInfoRepo.updateStatus(hash2, ImageStatus.DONE));

        // 2. 以不同大小寫／尾斜線重複匯入同資料夾 -> 不報錯、不新增、不覆蓋 done、ConfigManager 不重複
        String altCasePath = folderA.toRealPath().toString().toLowerCase(Locale.ROOT) + "\\";
        List<ImageInfo> duplicateImport = imageImport.importFolder(altCasePath, ScanScope.CURRENT_FOLDER_ONLY);
        assertTrue(duplicateImport.isEmpty());
        assertEquals(2L, basicInfoRepo.count());
        assertEquals(ImageStatus.DONE, basicInfoRepo.findByImageHash(hash1).orElseThrow().getStatus());
        assertEquals(ImageStatus.DONE, basicInfoRepo.findByImageHash(hash2).orElseThrow().getStatus());
        assertEquals(1, configManager.getBoundFolders().size());
        assertEquals(ScanScope.CURRENT_FOLDER_ONLY, configManager.getBoundFolders().get(0).getScanScope());

        // 3. 以「含子資料夾」重匯 FolderA -> 僅新增 subA 的 1 張 not yet，ConfigManager 升級為 INCLUDE_SUBFOLDERS
        List<ImageInfo> upgradedImport = imageImport.importFolder(folderA, true);
        assertEquals(1, upgradedImport.size());
        assertEquals(getHash.getSha256(imgSub), upgradedImport.get(0).getImageHash());
        assertEquals(400, upgradedImport.get(0).getWidth());
        assertEquals(300, upgradedImport.get(0).getLength());
        assertEquals(ImageStatus.NOT_YET, upgradedImport.get(0).getStatus());
        assertEquals(1, configManager.getBoundFolders().size());
        assertEquals(ScanScope.INCLUDE_SUBFOLDERS, configManager.getBoundFolders().get(0).getScanScope());

        // 4. 跨資料夾重複 SHA-256（完全複製 img1 至 FolderB）+ 1 張真正新圖 -> 不報錯、不覆蓋既有 done、僅匯入新圖
        Path duplicateCopy = folderB.resolve("copy_of_one.png");
        Files.copy(img1, duplicateCopy);
        Path uniqueInB = TestImageFixtures.writeJpeg(folderB.resolve("unique.jfif"), 256, 192, Color.GRAY);

        List<ImageInfo> folderBImport = imageImport.importFolder(folderB, false);
        assertEquals(1, folderBImport.size());
        assertEquals(getHash.getSha256(uniqueInB), folderBImport.get(0).getImageHash());
        assertEquals(4L, basicInfoRepo.count());
        // 既有 img1 維持 done 且保留原 FilePath
        ImageInfo persistedImg1 = basicInfoRepo.findByImageHash(hash1).orElseThrow();
        assertEquals(ImageStatus.DONE, persistedImg1.getStatus());
        assertEquals(img1.toRealPath().toString(), persistedImg1.getFilePath());
        // ConfigManager 新增 FolderB（共 2 筆綁定資料夾）
        assertEquals(2, configManager.getBoundFolders().size());
    }

    @Test
    void importFilesAndImportPaths_writeOnlyToBasicInfoRepoWithoutModifyingConfigManager() throws Exception {
        Path folder = Files.createDirectories(tempDir.resolve("IncrementalDir"));
        Path imgA = TestImageFixtures.writePng(folder.resolve("inc_a.png"), 128, 96, Color.PINK);
        Path imgB = TestImageFixtures.writeWebpVp8l(folder.resolve("inc_b.webp"), 256, 128);
        Path ignoredTxt = Files.writeString(folder.resolve("readme.txt"), "not an image");

        assertFalse(Files.exists(configManager.getConfigFile()), "呼叫 importPaths 前 config.json 尚未建立");

        List<ImageInfo> inserted = imageImport.importPaths(List.of(imgA, imgB, ignoredTxt));
        assertEquals(2, inserted.size());
        assertEquals(2L, basicInfoRepo.count());
        assertTrue(inserted.stream().allMatch(img -> img.getStatus() == ImageStatus.NOT_YET));
        assertTrue(inserted.stream().allMatch(img -> img.getDHash() == null && img.getPHash() == null));

        // 確認 importPaths 絕不觸碰或寫入 ConfigManager
        assertFalse(Files.exists(configManager.getConfigFile()), "importPaths 不應建立或修改 config.json");

        // 重複呼叫 importFiles 應略過已存在路徑
        List<ImageInfo> secondCall = imageImport.importFiles(List.of(imgA.toString(), imgB.toString()));
        assertTrue(secondCall.isEmpty());
        assertFalse(Files.exists(configManager.getConfigFile()), "importFiles 亦不應修改 config.json");
    }

    @Test
    void importFolder_withZeroValidImagesDoesNotModifyConfigManager() throws Exception {
        Path emptyFolder = Files.createDirectories(tempDir.resolve("NoImagesHere"));
        Files.writeString(emptyFolder.resolve("only_text.txt"), "hello");

        List<ImageInfo> imported = imageImport.importFolder(emptyFolder, true);
        assertTrue(imported.isEmpty());
        assertEquals(0L, basicInfoRepo.count());
        assertFalse(Files.exists(configManager.getConfigFile()));
    }
}

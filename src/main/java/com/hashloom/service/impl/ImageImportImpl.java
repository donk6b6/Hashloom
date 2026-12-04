package com.hashloom.service.impl;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.ScanScope;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.ConfigManager;
import com.hashloom.service.GetEXIF;
import com.hashloom.service.GetHash;
import com.hashloom.service.ImageImport;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * ImageImport 服務正式實作（階段 2-2，取代 MockImageImport）。
 *
 * <p>對齊 architecture.md 1.2、2.1、2.5、3.3.2 與 4.1：
 * <ul>
 *   <li>嚴格限定支援格式：JPEG、JPG、PNG、WEBP、JFIF（副檔名不分大小寫）。</li>
 *   <li>匯入前先正規化路徑並比對 {@link BasicInfoRepo#findAllFilePaths()} 略過既有檔案，省去重複 I/O 與雜湊計算。</li>
 *   <li>透過 {@link GetEXIF} 與 {@link GetHash} 萃取尺寸、建立時間與 SHA-256，並以 {@code INSERT OR IGNORE} 寫入
 *       {@link BasicInfoRepo}（{@code Status = 'not yet'}、{@code dHash = NULL}、{@code pHash = NULL}）。</li>
 *   <li>{@link #importFolder} 會將正規化資料夾路徑與掃描範圍去重寫入 {@link ConfigManager}；
 *       {@link #importFiles}／{@link #importPaths} 僅寫入 {@link BasicInfoRepo}，不修改 {@link ConfigManager}。</li>
 * </ul>
 */
public class ImageImportImpl implements ImageImport {

    public static final Set<String> SUPPORTED_EXTENSIONS = Set.of("jpeg", "jpg", "png", "webp", "jfif");

    private static final System.Logger LOGGER = System.getLogger(ImageImportImpl.class.getName());

    private final GetEXIF getEXIF;
    private final GetHash getHash;
    private final BasicInfoRepo basicInfoRepo;
    private final ConfigManager configManager;

    public ImageImportImpl(
            GetEXIF getEXIF,
            GetHash getHash,
            BasicInfoRepo basicInfoRepo,
            ConfigManager configManager) {
        this.getEXIF = Objects.requireNonNull(getEXIF, "getEXIF must not be null");
        this.getHash = Objects.requireNonNull(getHash, "getHash must not be null");
        this.basicInfoRepo = Objects.requireNonNull(basicInfoRepo, "basicInfoRepo must not be null");
        this.configManager = Objects.requireNonNull(configManager, "configManager must not be null");
    }

    /**
     * 檢查檔案名稱副檔名是否屬於支援之圖片格式（JPEG / JPG / PNG / WEBP / JFIF，不分大小寫）。
     */
    public static boolean isSupportedImagePath(Path path) {
        if (path == null) {
            return false;
        }
        Path fileName = path.getFileName();
        return fileName != null && isSupportedFileName(fileName.toString());
    }

    /**
     * 檢查路徑字串之副檔名是否屬於支援之圖片格式（JPEG / JPG / PNG / WEBP / JFIF，不分大小寫）。
     */
    public static boolean isSupportedImagePath(String filePath) {
        if (filePath == null || filePath.isBlank()) {
            return false;
        }
        String trimmed = filePath.strip();
        int slash = Math.max(trimmed.lastIndexOf('\\'), trimmed.lastIndexOf('/'));
        String fileName = slash >= 0 ? trimmed.substring(slash + 1) : trimmed;
        return isSupportedFileName(fileName);
    }

    private static boolean isSupportedFileName(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0 || dot == fileName.length() - 1) {
            return false;
        }
        String ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        return SUPPORTED_EXTENSIONS.contains(ext);
    }

    @Override
    public int countSupportedImages(String folderPath, ScanScope scanScope) {
        Path directory = resolveExistingDirectory(folderPath);
        if (directory == null) {
            return 0;
        }
        boolean includeSubfolders = scanScope == ScanScope.INCLUDE_SUBFOLDERS;
        return scanSupportedImages(directory, includeSubfolders).size();
    }

    @Override
    public List<ImageInfo> importFolder(String folderPath, ScanScope scanScope) {
        Path directory = resolveExistingDirectory(folderPath);
        if (directory == null) {
            return List.of();
        }
        boolean includeSubfolders = scanScope == ScanScope.INCLUDE_SUBFOLDERS;
        List<Path> discovered = scanSupportedImages(directory, includeSubfolders);
        if (discovered.isEmpty()) {
            return List.of();
        }

        // 對齊 architecture.md 2.5 與 3.3.2：僅於 chosen_valid > 0 時寫入正規化資料夾與掃描範圍
        String normalizedFolder = ConfigManager.normalizeFolderPath(directory.toString());
        configManager.addBoundFolder(normalizedFolder, includeSubfolders);

        return importNormalizedPaths(discovered);
    }

    @Override
    public List<ImageInfo> importFiles(List<String> filePaths) {
        if (filePaths == null || filePaths.isEmpty()) {
            return List.of();
        }
        List<Path> candidatePaths = new ArrayList<>(filePaths.size());
        for (String rawPath : filePaths) {
            if (rawPath == null || rawPath.isBlank()) {
                continue;
            }
            try {
                candidatePaths.add(Paths.get(rawPath.strip()));
            } catch (InvalidPathException ex) {
                LOGGER.log(System.Logger.Level.WARNING, "Skipping invalid file path: {0}", rawPath);
            }
        }
        return importNormalizedPaths(candidatePaths);
    }

    private List<ImageInfo> importNormalizedPaths(List<Path> candidatePaths) {
        if (candidatePaths.isEmpty()) {
            return List.of();
        }

        Set<String> existingPathKeys = new HashSet<>();
        for (String existingPath : basicInfoRepo.findAllFilePaths()) {
            existingPathKeys.add(pathComparisonKey(existingPath));
        }

        List<ImageInfo> newlyInserted = new ArrayList<>();
        for (Path rawPath : candidatePaths) {
            if (rawPath == null || !isSupportedImagePath(rawPath) || !Files.isRegularFile(rawPath)) {
                continue;
            }
            Path normalizedPath = normalizeFilePath(rawPath);
            String normalizedPathStr = normalizedPath.toString();
            String comparisonKey = pathComparisonKey(normalizedPathStr);
            if (!existingPathKeys.add(comparisonKey)) {
                // 已存在於 BasicInfo 或同批次已處理，直接略過避免重複 I/O 與雜湊計算
                continue;
            }

            try {
                GetEXIF.ImageMetadata metadata = getEXIF.extract(normalizedPath);
                String sha256 = getHash.getSha256(normalizedPath);
                ImageInfo record = new ImageInfo(
                        sha256,
                        null,
                        null,
                        normalizedPathStr,
                        metadata.dateCreate(),
                        metadata.length(),
                        metadata.width(),
                        ImageStatus.NOT_YET);
                if (basicInfoRepo.insertIgnore(record)) {
                    newlyInserted.add(record);
                }
            } catch (IOException | RuntimeException ex) {
                LOGGER.log(System.Logger.Level.WARNING,
                        "Failed to parse or import image file, skipping: " + normalizedPathStr, ex);
            }
        }
        return newlyInserted;
    }

    private static Path resolveExistingDirectory(String folderPath) {
        if (folderPath == null || folderPath.isBlank()) {
            return null;
        }
        try {
            Path path = Paths.get(folderPath.strip()).toAbsolutePath().normalize();
            if (!Files.isDirectory(path)) {
                return null;
            }
            try {
                return path.toRealPath();
            } catch (IOException | SecurityException ignored) {
                return path;
            }
        } catch (InvalidPathException ex) {
            return null;
        }
    }

    private static List<Path> scanSupportedImages(Path directory, boolean includeSubfolders) {
        int maxDepth = includeSubfolders ? Integer.MAX_VALUE : 1;
        List<Path> found = new ArrayList<>();
        try {
            Files.walkFileTree(
                    directory,
                    EnumSet.noneOf(FileVisitOption.class),
                    maxDepth,
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (attrs.isRegularFile() && isSupportedImagePath(file)) {
                                found.add(file);
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException exc) {
                            LOGGER.log(System.Logger.Level.WARNING,
                                    "Skipping inaccessible path during scan: {0} ({1})", file, exc.getMessage());
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException ex) {
            LOGGER.log(System.Logger.Level.WARNING, "Failed to scan directory: " + directory, ex);
        }
        found.sort(Comparator.comparing(path -> pathComparisonKey(path.toString())));
        return found;
    }

    static Path normalizeFilePath(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        try {
            return normalized.toRealPath();
        } catch (IOException | SecurityException ignored) {
            return normalized;
        }
    }

    static String pathComparisonKey(String filePath) {
        String trimmed = filePath == null ? "" : filePath.strip();
        if (trimmed.isEmpty()) {
            return "";
        }
        try {
            return Paths.get(trimmed).toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
        } catch (InvalidPathException ex) {
            return trimmed.toLowerCase(Locale.ROOT);
        }
    }
}

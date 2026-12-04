package com.hashloom.service;

import com.drew.imaging.ImageMetadataReader;
import com.drew.imaging.ImageProcessingException;
import com.drew.metadata.Directory;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifIFD0Directory;
import com.drew.metadata.exif.ExifSubIFDDirectory;
import com.drew.metadata.jpeg.JpegDirectory;
import com.drew.metadata.png.PngDirectory;
import com.drew.metadata.webp.WebpDirectory;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Date;
import java.util.Iterator;
import java.util.Objects;
import java.util.TimeZone;

/**
 * 圖片中繼資料萃取服務（對齊 architecture.md 1.2 與 2.1：GetEXIF ..> metadata-extractor）。
 *
 * <p>負責解析圖片寬度（Width）、高度（Length）與建立時間（DateCreate）：
 * <ul>
 *   <li>支援格式：JPEG、JPG、PNG、WEBP、JFIF。</li>
 *   <li>優先透過 metadata-extractor 解析格式專屬目錄與 EXIF 資訊，必要時以 ImageIO 標頭讀取做尺寸備援。</li>
 *   <li>若圖片缺乏 EXIF 拍攝／建立時間，自動回退使用檔案最後修改時間（{@link Files#getLastModifiedTime}）。</li>
 * </ul>
 */
public class GetEXIF {

    /**
     * 圖片中繼資料值物件（Width = 寬度像素、Length = 高度像素、DateCreate = 建立時間）。
     */
    public record ImageMetadata(int width, int length, LocalDateTime dateCreate) {
        public ImageMetadata {
            if (width <= 0 || length <= 0) {
                throw new IllegalArgumentException(
                        "Image dimensions must be positive: width=" + width + ", length=" + length);
            }
            Objects.requireNonNull(dateCreate, "dateCreate must not be null");
        }
    }

    /**
     * 解析指定圖片檔案之寬度、高度與建立時間。
     */
    public ImageMetadata extract(Path filePath) throws IOException {
        Objects.requireNonNull(filePath, "filePath must not be null");
        if (!Files.isRegularFile(filePath)) {
            throw new IOException("Image file does not exist or is not a regular file: " + filePath);
        }

        Metadata metadata = readMetadataQuietly(filePath);
        Dimensions dimensions = extractDimensions(metadata);
        if (dimensions == null) {
            dimensions = readDimensionsViaImageIO(filePath);
        }
        if (dimensions == null || dimensions.width() <= 0 || dimensions.height() <= 0) {
            throw new IOException("Unable to determine valid image dimensions for: " + filePath);
        }

        LocalDateTime dateCreate = extractDateCreate(metadata);
        if (dateCreate == null) {
            dateCreate = readFileLastModifiedTime(filePath);
        }
        return new ImageMetadata(dimensions.width(), dimensions.height(), dateCreate);
    }

    /**
     * 解析指定路徑字串對應圖片檔案之寬度、高度與建立時間。
     */
    public ImageMetadata extract(String filePath) throws IOException {
        if (filePath == null || filePath.isBlank()) {
            throw new IllegalArgumentException("filePath must not be blank");
        }
        return extract(Paths.get(filePath.strip()));
    }

    private static Metadata readMetadataQuietly(Path filePath) throws IOException {
        try (InputStream stream = new BufferedInputStream(Files.newInputStream(filePath))) {
            return ImageMetadataReader.readMetadata(stream, Files.size(filePath));
        } catch (ImageProcessingException ignored) {
            // 部分極簡或非標準標頭圖檔可能不被 metadata-extractor 識別，交由後續 ImageIO 與檔案時間備援
            return null;
        }
    }

    private static Dimensions extractDimensions(Metadata metadata) {
        if (metadata == null) {
            return null;
        }

        Dimensions dims = readPair(metadata.getFirstDirectoryOfType(JpegDirectory.class),
                JpegDirectory.TAG_IMAGE_WIDTH, JpegDirectory.TAG_IMAGE_HEIGHT);
        if (dims != null) {
            return dims;
        }

        for (PngDirectory pngDirectory : metadata.getDirectoriesOfType(PngDirectory.class)) {
            dims = readPair(pngDirectory, PngDirectory.TAG_IMAGE_WIDTH, PngDirectory.TAG_IMAGE_HEIGHT);
            if (dims != null) {
                return dims;
            }
        }

        dims = readPair(metadata.getFirstDirectoryOfType(WebpDirectory.class),
                WebpDirectory.TAG_IMAGE_WIDTH, WebpDirectory.TAG_IMAGE_HEIGHT);
        if (dims != null) {
            return dims;
        }

        dims = readPair(metadata.getFirstDirectoryOfType(ExifSubIFDDirectory.class),
                ExifSubIFDDirectory.TAG_EXIF_IMAGE_WIDTH, ExifSubIFDDirectory.TAG_EXIF_IMAGE_HEIGHT);
        if (dims != null) {
            return dims;
        }

        return readPair(metadata.getFirstDirectoryOfType(ExifIFD0Directory.class),
                ExifIFD0Directory.TAG_IMAGE_WIDTH, ExifIFD0Directory.TAG_IMAGE_HEIGHT);
    }

    private static Dimensions readPair(Directory directory, int widthTag, int heightTag) {
        if (directory == null) {
            return null;
        }
        Integer width = directory.getInteger(widthTag);
        Integer height = directory.getInteger(heightTag);
        if (width != null && height != null && width > 0 && height > 0) {
            return new Dimensions(width, height);
        }
        return null;
    }

    private static Dimensions readDimensionsViaImageIO(Path filePath) throws IOException {
        try (ImageInputStream imageInput = ImageIO.createImageInputStream(filePath.toFile())) {
            if (imageInput == null) {
                return null;
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(imageInput);
            while (readers.hasNext()) {
                ImageReader reader = readers.next();
                try {
                    reader.setInput(imageInput, true, true);
                    int width = reader.getWidth(0);
                    int height = reader.getHeight(0);
                    if (width > 0 && height > 0) {
                        return new Dimensions(width, height);
                    }
                } catch (IOException | RuntimeException ignored) {
                    // 嘗試下一個 ImageReader
                } finally {
                    reader.dispose();
                }
            }
        }
        return null;
    }

    private static LocalDateTime extractDateCreate(Metadata metadata) {
        if (metadata == null) {
            return null;
        }
        TimeZone localTimeZone = TimeZone.getDefault();

        ExifSubIFDDirectory subIfd = metadata.getFirstDirectoryOfType(ExifSubIFDDirectory.class);
        if (subIfd != null) {
            Date date = firstNonNull(
                    subIfd.getDateOriginal(localTimeZone),
                    subIfd.getDateDigitized(localTimeZone),
                    subIfd.getDate(ExifSubIFDDirectory.TAG_DATETIME, localTimeZone));
            if (date != null) {
                return toLocalDateTime(date);
            }
        }

        ExifIFD0Directory ifd0 = metadata.getFirstDirectoryOfType(ExifIFD0Directory.class);
        if (ifd0 != null) {
            Date date = ifd0.getDate(ExifIFD0Directory.TAG_DATETIME, localTimeZone);
            if (date != null) {
                return toLocalDateTime(date);
            }
        }

        return null;
    }

    private static Date firstNonNull(Date... candidates) {
        for (Date candidate : candidates) {
            if (candidate != null) {
                return candidate;
            }
        }
        return null;
    }

    private static LocalDateTime toLocalDateTime(Date date) {
        return LocalDateTime.ofInstant(date.toInstant(), ZoneId.systemDefault());
    }

    private static LocalDateTime readFileLastModifiedTime(Path filePath) throws IOException {
        Instant modified = Files.getLastModifiedTime(filePath).toInstant();
        return LocalDateTime.ofInstant(modified, ZoneId.systemDefault());
    }

    private record Dimensions(int width, int height) {
    }
}

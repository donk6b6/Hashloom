package com.hashloom.service;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Objects;

/**
 * 圖片檔案雜湊計算服務（對齊 architecture.md 1.2：GetHash -> HashTool）。
 */
public class GetHash {

    private final HashTool hashTool;

    public GetHash() {
        this(new HashTool());
    }

    public GetHash(HashTool hashTool) {
        this.hashTool = Objects.requireNonNull(hashTool, "hashTool must not be null");
    }

    /**
     * 計算指定圖片檔案之 SHA-256 十六進位字串。
     */
    public String getSha256(Path filePath) throws IOException {
        Objects.requireNonNull(filePath, "filePath must not be null");
        return hashTool.computeSha256(filePath);
    }

    /**
     * 計算指定路徑字串對應圖片檔案之 SHA-256 十六進位字串。
     */
    public String getSha256(String filePath) throws IOException {
        if (filePath == null || filePath.isBlank()) {
            throw new IllegalArgumentException("filePath must not be blank");
        }
        return getSha256(Paths.get(filePath.strip()));
    }
}

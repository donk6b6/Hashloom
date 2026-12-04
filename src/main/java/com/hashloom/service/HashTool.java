package com.hashloom.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * 檔案串流 SHA-256 雜湊運算輔助工具（對齊 architecture.md 1.2：HashTool ..> java.security.MessageDigest）。
 */
public class HashTool {

    private static final String ALGORITHM_SHA_256 = "SHA-256";
    private static final int STREAM_BUFFER_SIZE = 64 * 1024;

    /**
     * 以串流方式讀取指定檔案並計算小寫 64 字元 SHA-256 十六進位字串。
     */
    public String computeSha256(Path filePath) throws IOException {
        Objects.requireNonNull(filePath, "filePath must not be null");
        if (!Files.isRegularFile(filePath)) {
            throw new IOException("File does not exist or is not a regular file: " + filePath);
        }
        try (InputStream inputStream = Files.newInputStream(filePath)) {
            return computeSha256(inputStream);
        }
    }

    /**
     * 以固定大小緩衝區串流讀取輸入串流並計算小寫 SHA-256 十六進位字串。
     */
    public String computeSha256(InputStream inputStream) throws IOException {
        Objects.requireNonNull(inputStream, "inputStream must not be null");
        MessageDigest digest = newSha256Digest();
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];
        int bytesRead;
        while ((bytesRead = inputStream.read(buffer)) != -1) {
            digest.update(buffer, 0, bytesRead);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest newSha256Digest() {
        try {
            return MessageDigest.getInstance(ALGORITHM_SHA_256);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 MessageDigest algorithm is unavailable", ex);
        }
    }
}

package com.hashloom.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 驗證 HashTool 串流 SHA-256 計算與 GetHash 服務正確性。
 */
class HashToolAndGetHashTest {

    @TempDir
    Path tempDir;

    @Test
    void computesExactSha256ForKnownContentAndLargeStreamingFile() throws Exception {
        HashTool hashTool = new HashTool();
        GetHash getHash = new GetHash(hashTool);

        // 標準測試向量："abc"
        Path smallFile = tempDir.resolve("abc.txt");
        Files.writeString(smallFile, "abc", StandardCharsets.UTF_8);
        String expectedAbc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        assertEquals(expectedAbc, hashTool.computeSha256(smallFile));
        assertEquals(expectedAbc, getHash.getSha256(smallFile));
        assertEquals(expectedAbc, getHash.getSha256(smallFile.toString()));

        // 超過單次串流緩衝區（64KB）之檔案，驗證多段串流讀取一致性
        byte[] largeBytes = new byte[200_000];
        for (int i = 0; i < largeBytes.length; i++) {
            largeBytes[i] = (byte) ((i * 31 + 17) & 0xFF);
        }
        Path largeFile = tempDir.resolve("large.bin");
        Files.write(largeFile, largeBytes);

        String expectedLarge = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(largeBytes));
        assertEquals(expectedLarge, getHash.getSha256(largeFile));
    }

    @Test
    void throwsIoExceptionForMissingFileOrDirectory() {
        GetHash getHash = new GetHash();
        assertThrows(IOException.class, () -> getHash.getSha256(tempDir.resolve("missing.jpg")));
        assertThrows(IOException.class, () -> getHash.getSha256(tempDir));
    }
}

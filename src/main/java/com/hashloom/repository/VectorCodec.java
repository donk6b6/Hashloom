package com.hashloom.repository;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;

/**
 * float32 特徵向量與 SQLite BLOB 之互轉工具（固定 little-endian，每維 4 bytes）。
 * 供 EmbeddingRepo（ImageEmbedding.Vector）與 TagDefRepo（TagDef.TextVector）共用。
 */
public final class VectorCodec {

    private VectorCodec() {
    }

    public static byte[] encode(float[] vector) {
        Objects.requireNonNull(vector, "vector must not be null");
        if (vector.length == 0) {
            throw new IllegalArgumentException("vector must not be empty");
        }
        ByteBuffer buffer = ByteBuffer.allocate(vector.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        buffer.asFloatBuffer().put(vector);
        return buffer.array();
    }

    public static float[] decode(byte[] blob) {
        Objects.requireNonNull(blob, "blob must not be null");
        if (blob.length == 0 || blob.length % Float.BYTES != 0) {
            throw new IllegalArgumentException("Invalid float32 vector blob length: " + blob.length);
        }
        float[] vector = new float[blob.length / Float.BYTES];
        ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(vector);
        return vector;
    }
}

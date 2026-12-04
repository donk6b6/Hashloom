package com.hashloom.service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 測試專用之最小合法 SigLIP 2 ONNX 模型（Protobuf 二進位格式，IR v8 / Opset 13）與
 * HuggingFace {@code tokenizer.json} 產生器，供 {@link SigLIPInferenceTest} 以真實
 * {@code OrtSession} 與真實 DJL {@code HuggingFaceTokenizer} 進行端對端推論與記憶體釋放驗證。
 */
public final class SigLIPTestFixtures {

    private static final int ONNX_DATA_TYPE_FLOAT = 1;
    private static final int ONNX_DATA_TYPE_INT64 = 7;
    private static final int ONNX_ATTR_TYPE_INT = 2;

    private SigLIPTestFixtures() {
    }

    /**
     * 建立最小 Vision Encoder {@code .onnx}：
     * <ul>
     *   <li>Input: {@code pixel_values} FLOAT {@code [batch, 3, imageSize, imageSize]}</li>
     *   <li>Graph: {@code GlobalAveragePool -> Flatten(axis=1) -> MatMul(W_vision[3, embedDim])}</li>
     *   <li>Output: {@code outputName} FLOAT {@code [batch, embedDim]}（可選額外輸出 3D {@code last_hidden_state}）</li>
     * </ul>
     */
    public static Path writeVisionOnnxModel(
            Path path,
            int imageSize,
            int embedDim,
            String outputName,
            boolean include3dHiddenStateFirst) throws IOException {
        Files.createDirectories(path.getParent());

        // W_vision shape [3, embedDim]: 讓 R、G、B 三通道投影至正交方向以便精確驗證前處理與 L2 正規化
        float[] weights = new float[3 * embedDim];
        for (int c = 0; c < 3; c++) {
            for (int d = 0; d < embedDim; d++) {
                weights[c * embedDim + d] = (d % 3 == c) ? (2.0f + 0.5f * c) : 0.1f * (c + 1);
            }
        }
        byte[] weightTensor = encodeFloatTensor("W_vision", new long[]{3L, embedDim}, weights);

        byte[] gapNode = encodeNode(
                "GlobalAveragePool",
                "gap_node",
                List.of("pixel_values"),
                List.of("pooled_4d"),
                List.of());
        byte[] flattenNode = encodeNode(
                "Flatten",
                "flatten_node",
                List.of("pooled_4d"),
                List.of("pooled_2d"),
                List.of(encodeIntAttribute("axis", 1L)));
        byte[] matmulNode = encodeNode(
                "MatMul",
                "proj_node",
                List.of("pooled_2d", "W_vision"),
                List.of(outputName),
                List.of());

        List<byte[]> nodes;
        List<byte[]> outputs;
        if (include3dHiddenStateFirst) {
            // Unsqueeze(pooled_2d, axes=[1]) -> [batch, 1, 3] 模擬 3D last_hidden_state 排在第一個輸出
            byte[] axesTensor = encodeInt64Tensor("unsq_axes", new long[]{1L}, new long[]{1L});
            byte[] unsqueezeNode = encodeNode(
                    "Unsqueeze",
                    "hidden_3d_node",
                    List.of("pooled_2d", "unsq_axes"),
                    List.of("last_hidden_state"),
                    List.of());
            nodes = List.of(gapNode, flattenNode, unsqueezeNode, matmulNode);
            outputs = List.of(
                    encodeValueInfo("last_hidden_state", ONNX_DATA_TYPE_FLOAT, new long[]{-1L, 1L, 3L}),
                    encodeValueInfo(outputName, ONNX_DATA_TYPE_FLOAT, new long[]{-1L, embedDim}));
            byte[] graph = encodeGraph(
                    "siglip2_vision_test_graph",
                    nodes,
                    List.of(weightTensor, axesTensor),
                    List.of(encodeValueInfo("pixel_values", ONNX_DATA_TYPE_FLOAT, new long[]{-1L, 3L, imageSize, imageSize})),
                    outputs);
            Files.write(path, encodeModel(graph));
            return path;
        }

        nodes = List.of(gapNode, flattenNode, matmulNode);
        outputs = List.of(encodeValueInfo(outputName, ONNX_DATA_TYPE_FLOAT, new long[]{-1L, embedDim}));
        byte[] graph = encodeGraph(
                "siglip2_vision_test_graph",
                nodes,
                List.of(weightTensor),
                List.of(encodeValueInfo("pixel_values", ONNX_DATA_TYPE_FLOAT, new long[]{-1L, 3L, imageSize, imageSize})),
                outputs);
        Files.write(path, encodeModel(graph));
        return path;
    }

    /**
     * 建立最小 Text Encoder {@code .onnx}：
     * <ul>
     *   <li>Input: {@code input_ids} INT64 {@code [batch, seqLen]}（可選包含 {@code attention_mask}）</li>
     *   <li>Graph: {@code Cast(input_ids -> FLOAT) -> MatMul(W_text[seqLen, embedDim])}</li>
     *   <li>Output: {@code outputName} FLOAT {@code [batch, embedDim]}</li>
     * </ul>
     */
    public static Path writeTextOnnxModel(
            Path path,
            int seqLen,
            int embedDim,
            String outputName,
            boolean includeAttentionMaskInput) throws IOException {
        Files.createDirectories(path.getParent());

        float[] weights = new float[seqLen * embedDim];
        for (int pos = 0; pos < seqLen; pos++) {
            for (int d = 0; d < embedDim; d++) {
                // 位置與維度皆具非對稱權重，確保不同 Token ID 序列與順序映射出可區分之非零向量
                weights[pos * embedDim + d] = ((pos + 1) * 0.15f) * (((d + pos) % 5 == 0) ? 3.0f : 0.4f + 0.1f * d);
            }
        }
        byte[] weightTensor = encodeFloatTensor("W_text", new long[]{seqLen, embedDim}, weights);

        byte[] castIdsNode = encodeNode(
                "Cast",
                "cast_ids",
                List.of("input_ids"),
                List.of("ids_float"),
                List.of(encodeIntAttribute("to", ONNX_DATA_TYPE_FLOAT)));

        List<byte[]> nodes;
        List<byte[]> inputs;
        if (includeAttentionMaskInput) {
            byte[] castMaskNode = encodeNode(
                    "Cast",
                    "cast_mask",
                    List.of("attention_mask"),
                    List.of("mask_float"),
                    List.of(encodeIntAttribute("to", ONNX_DATA_TYPE_FLOAT)));
            byte[] mulNode = encodeNode(
                    "Mul",
                    "masked_ids_node",
                    List.of("ids_float", "mask_float"),
                    List.of("effective_ids"),
                    List.of());
            byte[] matmulNode = encodeNode(
                    "MatMul",
                    "text_proj",
                    List.of("effective_ids", "W_text"),
                    List.of(outputName),
                    List.of());
            nodes = List.of(castIdsNode, castMaskNode, mulNode, matmulNode);
            inputs = List.of(
                    encodeValueInfo("input_ids", ONNX_DATA_TYPE_INT64, new long[]{-1L, seqLen}),
                    encodeValueInfo("attention_mask", ONNX_DATA_TYPE_INT64, new long[]{-1L, seqLen}));
        } else {
            byte[] matmulNode = encodeNode(
                    "MatMul",
                    "text_proj",
                    List.of("ids_float", "W_text"),
                    List.of(outputName),
                    List.of());
            nodes = List.of(castIdsNode, matmulNode);
            inputs = List.of(encodeValueInfo("input_ids", ONNX_DATA_TYPE_INT64, new long[]{-1L, seqLen}));
        }

        byte[] graph = encodeGraph(
                "siglip2_text_test_graph",
                nodes,
                List.of(weightTensor),
                inputs,
                List.of(encodeValueInfo(outputName, ONNX_DATA_TYPE_FLOAT, new long[]{-1L, embedDim})));
        Files.write(path, encodeModel(graph));
        return path;
    }

    /**
     * 建立真實可由 DJL {@code HuggingFaceTokenizer}（Rust {@code tokenizers} JNI）載入之多語系 {@code tokenizer.json}。
     * 包含 {@code <pad>=0}、{@code <eos>=1}、{@code <bos>=2}、{@code <unk>=3} 及繁體中文／英文標籤詞彙，
     * 並透過 {@code TemplateProcessing} 於序列末端附加 {@code <eos>}（對齊 SigLIP 2 分詞結構）。
     */
    public static Path writeHuggingFaceTokenizerJson(Path path) throws IOException {
        Files.createDirectories(path.getParent());
        String json = """
                {
                  "version": "1.0",
                  "truncation": null,
                  "padding": null,
                  "added_tokens": [
                    { "id": 0, "content": "<pad>", "single_word": false, "lstrip": false, "rstrip": false, "normalized": false, "special": true },
                    { "id": 1, "content": "<eos>", "single_word": false, "lstrip": false, "rstrip": false, "normalized": false, "special": true },
                    { "id": 2, "content": "<bos>", "single_word": false, "lstrip": false, "rstrip": false, "normalized": false, "special": true },
                    { "id": 3, "content": "<unk>", "single_word": false, "lstrip": false, "rstrip": false, "normalized": false, "special": true }
                  ],
                  "normalizer": {
                    "type": "Lowercase"
                  },
                  "pre_tokenizer": {
                    "type": "Whitespace"
                  },
                  "post_processor": {
                    "type": "TemplateProcessing",
                    "single": [
                      { "Sequence": { "id": "A", "type_id": 0 } },
                      { "SpecialToken": { "id": "<eos>", "type_id": 0 } }
                    ],
                    "pair": [
                      { "Sequence": { "id": "A", "type_id": 0 } },
                      { "SpecialToken": { "id": "<eos>", "type_id": 0 } },
                      { "Sequence": { "id": "B", "type_id": 0 } },
                      { "SpecialToken": { "id": "<eos>", "type_id": 0 } }
                    ],
                    "special_tokens": {
                      "<eos>": { "id": "<eos>", "ids": [1], "tokens": ["<eos>"] }
                    }
                  },
                  "decoder": null,
                  "model": {
                    "type": "WordLevel",
                    "vocab": {
                      "<pad>": 0,
                      "<eos>": 1,
                      "<bos>": 2,
                      "<unk>": 3,
                      "少女": 4,
                      "海灘": 5,
                      "泳裝": 6,
                      "風景": 7,
                      "室內": 8,
                      "夜景": 9,
                      "girl": 10,
                      "beach": 11,
                      "sunset": 12,
                      "a": 13,
                      "photo": 14,
                      "of": 15
                    },
                    "unk_token": "<unk>"
                  }
                }
                """;
        Files.writeString(path, json, StandardCharsets.UTF_8);
        return path;
    }

    // ------------------------------------------------------------------ Minimal ONNX Protobuf wire-format encoder

    private static byte[] encodeModel(byte[] graphBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarintField(out, 1, 8L); // ir_version = 8
        writeStringField(out, 2, "hashloom-test");
        writeBytesField(out, 7, graphBytes); // graph

        ByteArrayOutputStream opset = new ByteArrayOutputStream();
        writeStringField(opset, 1, ""); // default ONNX domain
        writeVarintField(opset, 2, 13L); // opset 13
        writeBytesField(out, 8, opset.toByteArray());
        return out.toByteArray();
    }

    private static byte[] encodeGraph(
            String name,
            List<byte[]> nodes,
            List<byte[]> initializers,
            List<byte[]> inputs,
            List<byte[]> outputs) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] node : nodes) {
            writeBytesField(out, 1, node);
        }
        writeStringField(out, 2, name);
        for (byte[] init : initializers) {
            writeBytesField(out, 5, init);
        }
        for (byte[] input : inputs) {
            writeBytesField(out, 11, input);
        }
        for (byte[] output : outputs) {
            writeBytesField(out, 12, output);
        }
        return out.toByteArray();
    }

    private static byte[] encodeNode(
            String opType,
            String name,
            List<String> inputs,
            List<String> outputs,
            List<byte[]> attributes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String in : inputs) {
            writeStringField(out, 1, in);
        }
        for (String output : outputs) {
            writeStringField(out, 2, output);
        }
        writeStringField(out, 3, name);
        writeStringField(out, 4, opType);
        for (byte[] attr : attributes) {
            writeBytesField(out, 5, attr);
        }
        return out.toByteArray();
    }

    private static byte[] encodeIntAttribute(String name, long value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeStringField(out, 1, name);
        writeVarintField(out, 3, value);
        writeVarintField(out, 20, ONNX_ATTR_TYPE_INT);
        return out.toByteArray();
    }

    private static byte[] encodeFloatTensor(String name, long[] dims, float[] values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (long dim : dims) {
            writeVarintField(out, 1, dim);
        }
        writeVarintField(out, 2, ONNX_DATA_TYPE_FLOAT);
        writeStringField(out, 8, name);

        ByteBuffer raw = ByteBuffer.allocate(values.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        raw.asFloatBuffer().put(values);
        writeBytesField(out, 9, raw.array());
        return out.toByteArray();
    }

    private static byte[] encodeInt64Tensor(String name, long[] dims, long[] values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (long dim : dims) {
            writeVarintField(out, 1, dim);
        }
        writeVarintField(out, 2, ONNX_DATA_TYPE_INT64);
        writeStringField(out, 8, name);

        ByteBuffer raw = ByteBuffer.allocate(values.length * Long.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        raw.asLongBuffer().put(values);
        writeBytesField(out, 9, raw.array());
        return out.toByteArray();
    }

    private static byte[] encodeValueInfo(String name, int elemType, long[] dims) {
        ByteArrayOutputStream shapeOut = new ByteArrayOutputStream();
        int dynamicCounter = 0;
        for (long dim : dims) {
            ByteArrayOutputStream dimOut = new ByteArrayOutputStream();
            if (dim > 0) {
                writeVarintField(dimOut, 1, dim); // dim_value
            } else {
                writeStringField(dimOut, 2, dynamicCounter++ == 0 ? "batch_size" : "dyn_" + dynamicCounter); // dim_param
            }
            writeBytesField(shapeOut, 1, dimOut.toByteArray());
        }

        ByteArrayOutputStream tensorTypeOut = new ByteArrayOutputStream();
        writeVarintField(tensorTypeOut, 1, elemType);
        writeBytesField(tensorTypeOut, 2, shapeOut.toByteArray());

        ByteArrayOutputStream typeProtoOut = new ByteArrayOutputStream();
        writeBytesField(typeProtoOut, 1, tensorTypeOut.toByteArray());

        ByteArrayOutputStream valueInfoOut = new ByteArrayOutputStream();
        writeStringField(valueInfoOut, 1, name);
        writeBytesField(valueInfoOut, 2, typeProtoOut.toByteArray());
        return valueInfoOut.toByteArray();
    }

    private static void writeVarintField(ByteArrayOutputStream out, int fieldNumber, long value) {
        writeRawVarint(out, ((long) fieldNumber << 3)); // wire type 0
        writeRawVarint(out, value);
    }

    private static void writeStringField(ByteArrayOutputStream out, int fieldNumber, String value) {
        writeBytesField(out, fieldNumber, value.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBytesField(ByteArrayOutputStream out, int fieldNumber, byte[] payload) {
        writeRawVarint(out, ((long) fieldNumber << 3) | 2L); // wire type 2 (length-delimited)
        writeRawVarint(out, payload.length);
        out.write(payload, 0, payload.length);
    }

    private static void writeRawVarint(ByteArrayOutputStream out, long value) {
        long current = value;
        while ((current & ~0x7FL) != 0L) {
            out.write((int) ((current & 0x7FL) | 0x80L));
            current >>>= 7;
        }
        out.write((int) current);
    }
}

package com.hashloom.repository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * Repository 內部共用之 SQL 小工具（IN 子句佔位符與分批）。
 */
final class SqlSupport {

    /** 單一 IN 子句最多綁定參數數量（遠低於 SQLite 預設上限，保守分批）。 */
    static final int MAX_IN_PARAMS = 500;

    private SqlSupport() {
    }

    static String placeholders(int count) {
        if (count <= 0) {
            throw new IllegalArgumentException("count must be positive");
        }
        return String.join(", ", Collections.nCopies(count, "?"));
    }

    /**
     * 去除 null 與重複值後，依 MAX_IN_PARAMS 切分為多個批次。
     */
    static <T> List<List<T>> distinctChunks(Collection<T> values) {
        Objects.requireNonNull(values, "values must not be null");
        List<T> distinct = new ArrayList<>(new LinkedHashSet<>(values));
        distinct.removeIf(Objects::isNull);
        List<List<T>> chunks = new ArrayList<>();
        for (int start = 0; start < distinct.size(); start += MAX_IN_PARAMS) {
            chunks.add(distinct.subList(start, Math.min(distinct.size(), start + MAX_IN_PARAMS)));
        }
        return chunks;
    }

    static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    static int sum(int[] updateCounts) {
        int total = 0;
        for (int count : updateCounts) {
            if (count > 0) {
                total += count;
            }
        }
        return total;
    }
}

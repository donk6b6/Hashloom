package com.hashloom.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * 多條件標籤查詢結構（多組 SearchCondition 之間採 OR 邏輯，每組內採 AND 邏輯）。
 * 例如：(少女 AND 海灘) OR (少女 AND 泳裝)。
 */
public final class SearchQuery {
    private final List<SearchCondition> conditions;

    public SearchQuery(List<SearchCondition> conditions) {
        Objects.requireNonNull(conditions, "conditions must not be null");
        List<SearchCondition> nonEmptyConditions = new ArrayList<>();
        for (SearchCondition condition : conditions) {
            if (condition != null && !condition.isEmpty()) {
                nonEmptyConditions.add(condition);
            }
        }
        this.conditions = Collections.unmodifiableList(nonEmptyConditions);
    }

    public static SearchQuery empty() {
        return new SearchQuery(Collections.emptyList());
    }

    public List<SearchCondition> getConditions() {
        return conditions;
    }

    public boolean isEmpty() {
        return conditions.isEmpty();
    }
}

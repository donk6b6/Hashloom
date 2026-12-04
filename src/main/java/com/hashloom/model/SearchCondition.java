package com.hashloom.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * 單一篩選條件組（組內多個標籤採 AND 邏輯，對應 PRD cite1 之 condition N）。
 */
public final class SearchCondition {
    private final List<Integer> tagIds;

    public SearchCondition(List<Integer> tagIds) {
        Objects.requireNonNull(tagIds, "tagIds must not be null");
        LinkedHashSet<Integer> deduplicated = new LinkedHashSet<>();
        for (Integer tagId : tagIds) {
            if (tagId != null) {
                deduplicated.add(tagId);
            }
        }
        this.tagIds = Collections.unmodifiableList(new ArrayList<>(deduplicated));
    }

    public List<Integer> getTagIds() {
        return tagIds;
    }

    public boolean isEmpty() {
        return tagIds.isEmpty();
    }
}

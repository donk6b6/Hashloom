package com.hashloom.service.impl;

import com.hashloom.model.ImageStatus;
import com.hashloom.model.TagInfo;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.repository.TagDefRepo;
import com.hashloom.service.TagUpdate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * TagUpdate 服務正式實作（階段 4-1，取代 MockTagUpdate）。
 *
 * <p>嚴格對齊 architecture.md 1.2、1.4 #2、2.1、2.3、3.1.1 與 3.4：
 * <ul>
 *   <li>{@link #initDefaultTags()}：若 {@code TagDef} 資料表為空，於單一交易內寫入內建預設標籤
 *       （{@code IsDefault = 1}、{@code TextVector = NULL}），重複呼叫具冪等性。</li>
 *   <li>{@link #getAllTags()}：透過 {@link TagDefRepo#findAll()} 讀取所有全域標籤。</li>
 *   <li>{@link #isValidNewTag(String)}：去除首尾空白後非空，且不與現有全域標籤重複（不分大小寫）。</li>
 *   <li>{@link #addGlobalTag(String)}：於單一 SQLite 交易（{@code BEGIN IMMEDIATE}）內寫入新標籤
 *       （{@code IsDefault = 0}、{@code TextVector = NULL}），並嚴格限定僅將 {@code Status = 'done'} 之既有圖片
 *       標記為 {@code Status = 'need update'}，保護 {@code Status = 'not yet'} 之新圖不被誤改。</li>
 * </ul>
 */
public class TagUpdateImpl implements TagUpdate {

    /** 系統首次建庫內建預設標籤清單（對齊 doc/DefaultTagList.md，共 33 個預設全域標籤）。 */
    public static final List<String> DEFAULT_TAG_NAMES = List.of(
            "女孩子",
            "男孩子",
            "少女",
            "少年",
            "大姊姊",
            "百合",
            "雙胞胎",
            "制服",
            "水手服",
            "泳裝",
            "女僕",
            "和服",
            "白髮",
            "眼鏡",
            "獸耳",
            "貓耳",
            "狐耳",
            "翅膀",
            "銀髮",
            "黑髮",
            "雙馬尾",
            "馬尾",
            "奇幻",
            "校園",
            "日式和風",
            "賽博龐克",
            "風景",
            "星空",
            "貓咪",
            "誘惑",
            "平胸",
            "幼女",
            "赤足");

    private final SQLiteConnection sqliteConnection;
    private final TagDefRepo tagDefRepo;
    private final BasicInfoRepo basicInfoRepo;
    private final List<String> defaultTagNames;

    public TagUpdateImpl(SQLiteConnection sqliteConnection) {
        this(
                Objects.requireNonNull(sqliteConnection, "sqliteConnection must not be null"),
                new TagDefRepo(sqliteConnection),
                new BasicInfoRepo(sqliteConnection),
                DEFAULT_TAG_NAMES);
    }

    public TagUpdateImpl(
            SQLiteConnection sqliteConnection,
            TagDefRepo tagDefRepo,
            BasicInfoRepo basicInfoRepo) {
        this(sqliteConnection, tagDefRepo, basicInfoRepo, DEFAULT_TAG_NAMES);
    }

    public TagUpdateImpl(
            SQLiteConnection sqliteConnection,
            BasicInfoRepo basicInfoRepo,
            TagDefRepo tagDefRepo) {
        this(sqliteConnection, tagDefRepo, basicInfoRepo, DEFAULT_TAG_NAMES);
    }

    public TagUpdateImpl(
            SQLiteConnection sqliteConnection,
            TagDefRepo tagDefRepo,
            BasicInfoRepo basicInfoRepo,
            List<String> defaultTagNames) {
        this.sqliteConnection = Objects.requireNonNull(sqliteConnection, "sqliteConnection must not be null");
        this.tagDefRepo = Objects.requireNonNull(tagDefRepo, "tagDefRepo must not be null");
        this.basicInfoRepo = Objects.requireNonNull(basicInfoRepo, "basicInfoRepo must not be null");
        Objects.requireNonNull(defaultTagNames, "defaultTagNames must not be null");
        List<String> sanitizedDefaults = new ArrayList<>(defaultTagNames.size());
        for (String name : defaultTagNames) {
            sanitizedDefaults.add(TagDefRepo.normalizeTagName(name));
        }
        this.defaultTagNames = Collections.unmodifiableList(sanitizedDefaults);
    }

    @Override
    public void initDefaultTags() {
        if (defaultTagNames.isEmpty() || !tagDefRepo.isEmpty()) {
            return;
        }
        sqliteConnection.inTransaction(connection -> {
            if (!tagDefRepo.isEmpty()) {
                return null;
            }
            for (String defaultTag : defaultTagNames) {
                tagDefRepo.insertTag(connection, defaultTag, true);
            }
            return null;
        });
    }

    @Override
    public List<TagInfo> getAllTags() {
        return List.copyOf(tagDefRepo.findAll());
    }

    @Override
    public boolean isValidNewTag(String tagName) {
        String normalized = normalizeOrNull(tagName);
        if (normalized == null) {
            return false;
        }
        return !tagDefRepo.existsByName(normalized);
    }

    @Override
    public Optional<TagInfo> addGlobalTag(String tagName) {
        String normalized = normalizeOrNull(tagName);
        if (normalized == null) {
            return Optional.empty();
        }
        return sqliteConnection.inTransaction(connection -> {
            Optional<TagInfo> inserted = tagDefRepo.insertTag(connection, normalized, false);
            if (inserted.isPresent()) {
                basicInfoRepo.updateStatusWhereCurrent(connection, ImageStatus.DONE, ImageStatus.NEED_UPDATE);
            }
            return inserted;
        });
    }

    private static String normalizeOrNull(String tagName) {
        if (tagName == null) {
            return null;
        }
        String stripped = tagName.strip();
        return stripped.isEmpty() ? null : stripped;
    }
}

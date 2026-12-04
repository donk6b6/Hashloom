package com.hashloom.model;

/**
 * 圖片 AI 處理狀態，嚴格對齊 architecture.md（not yet / done / need update）。
 */
public enum ImageStatus {
    NOT_YET("not yet"),
    DONE("done"),
    NEED_UPDATE("need update");

    private final String value;

    ImageStatus(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }

    public static ImageStatus fromValue(String value) {
        if (value == null) {
            throw new IllegalArgumentException("ImageStatus value must not be null");
        }
        for (ImageStatus status : values()) {
            if (status.value.equals(value)) {
                return status;
            }
        }
        throw new IllegalArgumentException("Unknown ImageStatus value: " + value);
    }
}

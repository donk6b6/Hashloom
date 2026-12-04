package com.hashloom.model;

/**
 * 系統執行狀態，嚴格對齊 architecture.md 與 PRD.md（stay / loading）。
 */
public enum SystemStatus {
    STAY("stay"),
    LOADING("loading");

    private final String value;

    SystemStatus(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }

    public static SystemStatus fromValue(String value) {
        if (value == null) {
            throw new IllegalArgumentException("SystemStatus value must not be null");
        }
        for (SystemStatus status : values()) {
            if (status.value.equals(value)) {
                return status;
            }
        }
        throw new IllegalArgumentException("Unknown SystemStatus value: " + value);
    }
}

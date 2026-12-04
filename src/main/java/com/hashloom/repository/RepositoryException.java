package com.hashloom.repository;

/**
 * Repository 層（SQLite / config.json）存取失敗之非受檢例外，避免 SQLException / IOException 洩漏至 Service 介面簽章。
 */
public class RepositoryException extends RuntimeException {

    public RepositoryException(String message) {
        super(message);
    }

    public RepositoryException(String message, Throwable cause) {
        super(message, cause);
    }
}

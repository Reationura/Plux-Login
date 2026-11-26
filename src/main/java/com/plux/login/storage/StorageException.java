package com.plux.login.storage;

/** A storage failure that must not be mistaken for an absent player or a failed CAS update. */
public class StorageException extends RuntimeException {
    public StorageException(String message) {
        super(message);
    }

    public StorageException(String message, Throwable cause) {
        super(message, cause);
    }
}

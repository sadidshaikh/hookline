package dev.hookline.api.web;

/** The request clashes with existing state, e.g. an app uid that is already taken. */
public class ConflictException extends RuntimeException {

    public ConflictException(String message) {
        super(message);
    }
}

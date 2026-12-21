package dev.hookline.api.web;

/**
 * A resource does not exist <b>or belongs to another tenant</b>. Both cases give the same 404, so a tenant cannot
 * learn whether another tenant's app or endpoint exists.
 */
public class NotFoundException extends RuntimeException {

    public NotFoundException(String what) {
        super(what + " not found");
    }
}

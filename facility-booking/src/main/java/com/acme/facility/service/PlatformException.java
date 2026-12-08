package com.acme.facility.service;

/** Raised for rule violations that are not booking conflicts: unauthorised actions, unknown ids, illegal state changes. */
public class PlatformException extends RuntimeException {
    public PlatformException(String message) {
        super(message);
    }
}

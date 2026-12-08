package com.acme.facility.engine;

/** One reason why a requested booking cannot be accepted. */
public record Conflict(Type type, String resourceId, String message, String conflictingBookingId) {

    public enum Type {
        ROOM_BOOKED,
        EQUIPMENT_BOOKED,
        MAINTENANCE,
        BLOCKED_SLOT,
        RESOURCE_UNAVAILABLE,
        OUTSIDE_OPERATING_HOURS,
        CLOSED_DAY,
        DURATION_EXCEEDED,
        CAPACITY_EXCEEDED,
        IN_PAST,
        ADVANCE_LIMIT_EXCEEDED,
        PERMISSION_DENIED,
        FIXED_EQUIPMENT_NOT_SEPARATE,
        EQUIPMENT_LOCATION_MISMATCH,
        UNKNOWN_RESOURCE
    }

    @Override
    public String toString() {
        return type + (resourceId == null ? "" : " [" + resourceId + "]") + ": " + message;
    }
}

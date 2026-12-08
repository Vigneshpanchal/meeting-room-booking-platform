package com.acme.facility.model;

/** A period during which a resource cannot be booked: planned maintenance or a manual block. */
public record Block(String id, String resourceId, TimeSlot slot, Type type, String reason, String createdBy) {

    public enum Type { MAINTENANCE, BLOCKED }
}

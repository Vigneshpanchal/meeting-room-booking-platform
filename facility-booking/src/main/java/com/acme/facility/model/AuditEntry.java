package com.acme.facility.model;

import java.time.Instant;

/** An immutable line of the audit trail: who did what to which entity, and when. */
public record AuditEntry(long seq, Instant at, String actorId, Action action,
                         String entityType, String entityId, String details) {

    public enum Action {
        BOOKING_REQUESTED, REQUEST_DENIED, BOOKING_CONFIRMED, BOOKING_REJECTED, BOOKING_CANCELLED,
        BOOKING_RESCHEDULED, BOOKING_COMPLETED, SERIES_CREATED,
        APPROVAL_ROUTED, APPROVAL_APPROVED, APPROVAL_REJECTED, APPROVAL_EXPIRED,
        BLOCK_ADDED, BLOCK_REMOVED, STATUS_CHANGED,
        FACILITY_CREATED, EQUIPMENT_CREATED, EMPLOYEE_CREATED
    }
}

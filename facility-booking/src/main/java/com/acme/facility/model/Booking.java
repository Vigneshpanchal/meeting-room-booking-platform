package com.acme.facility.model;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A reservation of a room and/or equipment for a time slot.
 *
 * Lifecycle:
 * PENDING_APPROVAL -> CONFIRMED | REJECTED | CANCELLED
 * CONFIRMED        -> CANCELLED | COMPLETED | PENDING_APPROVAL (only when a reschedule triggers new approval rules)
 *
 * PENDING_APPROVAL and CONFIRMED bookings both HOLD their resources so nobody else can take the slot
 * while a decision is awaited.
 */
public final class Booking {

    public enum Status {
        PENDING_APPROVAL, CONFIRMED, REJECTED, CANCELLED, COMPLETED;

        public boolean holdsResources() { return this == PENDING_APPROVAL || this == CONFIRMED; }

        public boolean fulfilled() { return this == CONFIRMED || this == COMPLETED; }

        boolean canMoveTo(Status next) {
            return switch (this) {
                case PENDING_APPROVAL -> next == CONFIRMED || next == REJECTED || next == CANCELLED;
                case CONFIRMED -> next == CANCELLED || next == COMPLETED || next == PENDING_APPROVAL;
                default -> false;
            };
        }
    }

    private final String id;
    private final String requesterId;
    private final String purpose;
    private final String facilityId;          // may be null for equipment-only bookings
    private final List<String> equipmentIds;
    private final int attendees;
    private final String seriesId;            // null for one-off bookings
    private final int occurrence;             // 1-based position inside the series
    private final Instant createdAt;

    private volatile TimeSlot slot;
    private volatile Status status = Status.PENDING_APPROVAL;
    private volatile Instant updatedAt;
    private volatile Instant cancelledAt;
    private volatile String cancelledBy;
    private volatile String cancelReason;
    private volatile boolean lateCancellation;

    public Booking(String id, String requesterId, String purpose, String facilityId, List<String> equipmentIds,
                   int attendees, TimeSlot slot, String seriesId, int occurrence, Instant createdAt) {
        this.id = Objects.requireNonNull(id);
        this.requesterId = Objects.requireNonNull(requesterId);
        this.purpose = purpose == null ? "" : purpose;
        this.facilityId = facilityId;
        this.equipmentIds = List.copyOf(equipmentIds);
        this.attendees = attendees;
        this.slot = Objects.requireNonNull(slot);
        this.seriesId = seriesId;
        this.occurrence = occurrence;
        this.createdAt = createdAt;
        this.updatedAt = createdAt;
    }

    public String id() { return id; }
    public String requesterId() { return requesterId; }
    public String purpose() { return purpose; }
    public String facilityId() { return facilityId; }
    public List<String> equipmentIds() { return equipmentIds; }
    public int attendees() { return attendees; }
    public String seriesId() { return seriesId; }
    public int occurrence() { return occurrence; }
    public Instant createdAt() { return createdAt; }
    public TimeSlot slot() { return slot; }
    public Status status() { return status; }
    public Instant updatedAt() { return updatedAt; }
    public Instant cancelledAt() { return cancelledAt; }
    public String cancelledBy() { return cancelledBy; }
    public String cancelReason() { return cancelReason; }
    public boolean lateCancellation() { return lateCancellation; }

    /** Every resource (room first, then equipment) this booking occupies. */
    public List<String> resourceIds() {
        List<String> ids = new ArrayList<>();
        if (facilityId != null) ids.add(facilityId);
        ids.addAll(equipmentIds);
        return ids;
    }

    public synchronized void transition(Status next, Instant at) {
        if (!status.canMoveTo(next)) {
            throw new IllegalStateException("Booking " + id + ": illegal transition " + status + " -> " + next);
        }
        status = next;
        updatedAt = at;
    }

    public synchronized void cancel(String by, String reason, boolean late, Instant at) {
        transition(Status.CANCELLED, at);
        this.cancelledBy = by;
        this.cancelReason = reason;
        this.lateCancellation = late;
        this.cancelledAt = at;
    }

    public synchronized void reschedule(TimeSlot newSlot, Instant at) {
        if (!status.holdsResources()) {
            throw new IllegalStateException("Booking " + id + " is " + status + " and cannot be rescheduled");
        }
        this.slot = Objects.requireNonNull(newSlot);
        this.updatedAt = at;
    }

    @Override
    public String toString() {
        return id + " " + status + " " + (facilityId == null ? "-" : facilityId)
                + (equipmentIds.isEmpty() ? "" : " +" + equipmentIds) + " " + slot;
    }
}

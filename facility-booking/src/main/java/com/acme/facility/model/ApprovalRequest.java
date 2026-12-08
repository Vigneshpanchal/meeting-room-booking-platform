package com.acme.facility.model;

import java.time.Instant;
import java.util.List;

/**
 * One approval decision needed for one or more bookings (a recurring series shares a single request,
 * so approvers are not flooded with one request per occurrence).
 */
public final class ApprovalRequest {

    public enum Status { PENDING, APPROVED, REJECTED, CANCELLED, EXPIRED }

    private final String id;
    private final List<String> bookingIds;
    private final String requesterId;
    private final Role requiredRole;
    private final String assignedApproverId; // null => any holder of requiredRole (or higher)
    private final List<String> ruleNames;
    private final Instant createdAt;

    private volatile Status status = Status.PENDING;
    private volatile String decidedBy;
    private volatile Instant decidedAt;
    private volatile String comment;

    public ApprovalRequest(String id, List<String> bookingIds, String requesterId, Role requiredRole,
                           String assignedApproverId, List<String> ruleNames, Instant createdAt) {
        this.id = id;
        this.bookingIds = List.copyOf(bookingIds);
        this.requesterId = requesterId;
        this.requiredRole = requiredRole;
        this.assignedApproverId = assignedApproverId;
        this.ruleNames = List.copyOf(ruleNames);
        this.createdAt = createdAt;
    }

    public String id() { return id; }
    public List<String> bookingIds() { return bookingIds; }
    public String requesterId() { return requesterId; }
    public Role requiredRole() { return requiredRole; }
    public String assignedApproverId() { return assignedApproverId; }
    public List<String> ruleNames() { return ruleNames; }
    public Instant createdAt() { return createdAt; }
    public Status status() { return status; }
    public String decidedBy() { return decidedBy; }
    public Instant decidedAt() { return decidedAt; }
    public String comment() { return comment; }

    public synchronized void close(Status newStatus, String by, String note, Instant at) {
        if (status != Status.PENDING) {
            throw new IllegalStateException("Approval " + id + " is already " + status);
        }
        this.status = newStatus;
        this.decidedBy = by;
        this.comment = note;
        this.decidedAt = at;
    }

    @Override
    public String toString() {
        return id + " " + status + " needs " + requiredRole
                + (assignedApproverId != null ? " (" + assignedApproverId + ")" : "") + " for " + bookingIds
                + " because " + ruleNames;
    }
}

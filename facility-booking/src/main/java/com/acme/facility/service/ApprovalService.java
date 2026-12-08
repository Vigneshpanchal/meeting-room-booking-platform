package com.acme.facility.service;

import com.acme.facility.engine.ReservationIndex;
import com.acme.facility.engine.ResourceLocks;
import com.acme.facility.model.ApprovalRequest;
import com.acme.facility.model.ApprovalRule;
import com.acme.facility.model.AuditEntry.Action;
import com.acme.facility.model.Booking;
import com.acme.facility.model.Employee;
import com.acme.facility.model.Equipment;
import com.acme.facility.model.Facility;
import com.acme.facility.model.Role;
import com.acme.facility.store.DataStore;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Routes bookings to the right approvers according to the configured {@link ApprovalRule}s and records decisions.
 *
 * Routing:
 * - requesters with role FACILITY_TEAM or ADMIN never need approval (they own the facilities);
 * - a MANAGER-level rule goes to the requester's own manager; if there is no usable manager the request escalates
 *   to the facility team;
 * - one request is created per distinct approver role, a booking is confirmed once ALL of them approve and is
 *   rejected as soon as ONE rejects;
 * - nobody can decide their own request.
 */
public final class ApprovalService {

    private final DataStore store;
    private final ReservationIndex index;
    private final ResourceLocks locks;
    private final AuditService audit;
    private final Clock clock;
    private final List<ApprovalRule> rules;

    public ApprovalService(DataStore store, ReservationIndex index, ResourceLocks locks, AuditService audit,
                           Clock clock, List<ApprovalRule> rules) {
        this.store = store;
        this.index = index;
        this.locks = locks;
        this.audit = audit;
        this.clock = clock;
        this.rules = List.copyOf(rules);
    }

    public List<ApprovalRule> rules() { return rules; }

    /** Ids of the rules a booking currently triggers (used to detect "new" approval needs on reschedule). */
    public Set<String> matchedRuleIds(Booking sample, int occurrences) {
        ApprovalRule.Context ctx = context(sample, occurrences);
        Set<String> ids = new TreeSet<>();
        for (ApprovalRule r : rules) {
            if (r.matches(ctx)) ids.add(r.id());
        }
        return ids;
    }

    /**
     * Decides whether the (just created, PENDING_APPROVAL) bookings need approval. If not they are confirmed
     * immediately; otherwise approval requests are created and the bookings stay pending while holding their slots.
     * Must be called while holding the bookings' resource locks.
     */
    public List<ApprovalRequest> route(List<Booking> bookings) {
        if (bookings.isEmpty()) return List.of();
        Booking first = bookings.get(0);
        Employee requester = store.employee(first.requesterId());
        ApprovalRule.Context ctx = context(first, bookings.size());

        Map<Role, List<String>> needed = new EnumMap<>(Role.class);
        if (!requester.role().atLeast(Role.FACILITY_TEAM)) {
            for (ApprovalRule rule : rules) {
                if (!rule.matches(ctx)) continue;
                Role role = rule.approverRole();
                if (role == Role.MANAGER && usableManager(requester) == null) role = Role.FACILITY_TEAM;
                needed.computeIfAbsent(role, k -> new ArrayList<>()).add(rule.name());
            }
        }

        if (needed.isEmpty()) {
            for (Booking b : bookings) {
                b.transition(Booking.Status.CONFIRMED, clock.instant());
                audit.record(b.requesterId(), Action.BOOKING_CONFIRMED, "BOOKING", b.id(), "No approval required: " + b.slot());
            }
            return List.of();
        }

        List<String> ids = bookings.stream().map(Booking::id).toList();
        List<ApprovalRequest> created = new ArrayList<>();
        for (Map.Entry<Role, List<String>> e : needed.entrySet()) {
            Employee manager = e.getKey() == Role.MANAGER ? usableManager(requester) : null;
            ApprovalRequest ar = new ApprovalRequest(store.nextId("AP"), ids, requester.id(), e.getKey(),
                    manager == null ? null : manager.id(), e.getValue(), clock.instant());
            store.put(ar);
            created.add(ar);
            audit.record(requester.id(), Action.APPROVAL_ROUTED, "APPROVAL", ar.id(),
                    "Routed to " + (manager != null ? manager.name() : e.getKey().toString()) + " for " + ids.size()
                            + " booking(s); rules: " + e.getValue());
        }
        return created;
    }

    /** Approve or reject. Rejection releases the slot immediately. */
    public ApprovalRequest decide(String approvalId, String approverId, boolean approve, String comment) {
        ApprovalRequest ar = store.approval(approvalId);
        if (ar == null) throw new PlatformException("Unknown approval request " + approvalId);
        Employee approver = store.employee(approverId);
        if (approver == null) throw new PlatformException("Unknown employee " + approverId);
        if (approver.id().equals(ar.requesterId())) {
            throw new PlatformException("Self-approval is not allowed (" + approver.name() + ")");
        }
        if (!approver.role().canApprove() || !mayDecide(approver, ar)) {
            throw new PlatformException(approver.name() + " is not authorised to decide " + ar.id()
                    + " (needs " + ar.requiredRole() + (ar.assignedApproverId() != null ? " " + ar.assignedApproverId() : "") + ")");
        }

        Set<String> resources = new TreeSet<>();
        for (String bid : ar.bookingIds()) {
            Booking b = store.booking(bid);
            if (b != null) resources.addAll(b.resourceIds());
        }
        locks.withLocks(resources, () -> {
            if (ar.status() != ApprovalRequest.Status.PENDING) {
                throw new PlatformException("Approval " + ar.id() + " is already " + ar.status());
            }
            if (!approve) {
                ar.close(ApprovalRequest.Status.REJECTED, approverId, comment, clock.instant());
                audit.record(approverId, Action.APPROVAL_REJECTED, "APPROVAL", ar.id(), nullToEmpty(comment));
                for (String bid : ar.bookingIds()) {
                    Booking b = store.booking(bid);
                    if (b.status() == Booking.Status.PENDING_APPROVAL) {
                        b.transition(Booking.Status.REJECTED, clock.instant());
                        index.remove(b);
                        audit.record(approverId, Action.BOOKING_REJECTED, "BOOKING", b.id(), "Rejected: " + nullToEmpty(comment));
                    }
                    // sibling requests for the same bookings are moot
                    for (ApprovalRequest other : store.approvalsForBooking(bid)) {
                        if (other != ar && other.status() == ApprovalRequest.Status.PENDING) {
                            other.close(ApprovalRequest.Status.CANCELLED, approverId, "Another approver rejected", clock.instant());
                        }
                    }
                }
            } else {
                ar.close(ApprovalRequest.Status.APPROVED, approverId, comment, clock.instant());
                audit.record(approverId, Action.APPROVAL_APPROVED, "APPROVAL", ar.id(), nullToEmpty(comment));
                for (String bid : ar.bookingIds()) {
                    Booking b = store.booking(bid);
                    if (b.status() != Booking.Status.PENDING_APPROVAL) continue;
                    boolean allApproved = store.approvalsForBooking(bid).stream()
                            .filter(a -> a.status() != ApprovalRequest.Status.CANCELLED)
                            .allMatch(a -> a.status() == ApprovalRequest.Status.APPROVED);
                    if (allApproved) {
                        b.transition(Booking.Status.CONFIRMED, clock.instant());
                        audit.record(approverId, Action.BOOKING_CONFIRMED, "BOOKING", b.id(), "All approvals granted");
                    }
                }
            }
        });
        return ar;
    }

    /** Requests currently waiting for a decision by {@code approverId}. */
    public List<ApprovalRequest> pendingFor(String approverId) {
        Employee approver = store.employee(approverId);
        if (approver == null || !approver.role().canApprove()) return List.of();
        return store.approvals().stream()
                .filter(a -> a.status() == ApprovalRequest.Status.PENDING)
                .filter(a -> !a.requesterId().equals(approverId))
                .filter(a -> mayDecide(approver, a))
                .sorted(java.util.Comparator.comparing(ApprovalRequest::id))
                .toList();
    }

    /** Called after bookings were cancelled: requests with no pending booking left are closed. */
    public void onBookingsClosed(List<Booking> closed, String actorId) {
        Set<String> seen = new LinkedHashSet<>();
        for (Booking b : closed) {
            for (ApprovalRequest ar : store.approvalsForBooking(b.id())) {
                if (ar.status() != ApprovalRequest.Status.PENDING || !seen.add(ar.id())) continue;
                boolean anyPending = ar.bookingIds().stream()
                        .map(store::booking).filter(Objects::nonNull)
                        .anyMatch(x -> x.status() == Booking.Status.PENDING_APPROVAL);
                if (!anyPending) {
                    ar.close(ApprovalRequest.Status.CANCELLED, actorId, "Booking cancelled", clock.instant());
                    audit.record(actorId, Action.APPROVAL_REJECTED, "APPROVAL", ar.id(), "Closed: booking cancelled before decision");
                }
            }
        }
    }

    /** Pending requests whose meeting would already have started are expired and their slots released. */
    public int expireStale() {
        LocalDateTime now = LocalDateTime.now(clock);
        int expired = 0;
        for (ApprovalRequest ar : new ArrayList<>(store.approvals())) {
            if (ar.status() != ApprovalRequest.Status.PENDING) continue;
            List<Booking> stale = ar.bookingIds().stream().map(store::booking).filter(Objects::nonNull)
                    .filter(b -> b.status() == Booking.Status.PENDING_APPROVAL && !b.slot().start().isAfter(now))
                    .toList();
            if (stale.isEmpty()) continue;
            Set<String> resources = new TreeSet<>();
            stale.forEach(b -> resources.addAll(b.resourceIds()));
            locks.withLocks(resources, () -> {
                for (Booking b : stale) {
                    if (b.status() != Booking.Status.PENDING_APPROVAL) continue;
                    b.transition(Booking.Status.REJECTED, clock.instant());
                    index.remove(b);
                    audit.record("SYSTEM", Action.APPROVAL_EXPIRED, "BOOKING", b.id(), "No decision before start time");
                }
                boolean anyPending = ar.bookingIds().stream().map(store::booking)
                        .anyMatch(x -> x.status() == Booking.Status.PENDING_APPROVAL);
                if (!anyPending && ar.status() == ApprovalRequest.Status.PENDING) {
                    ar.close(ApprovalRequest.Status.EXPIRED, "SYSTEM", "Expired", clock.instant());
                }
            });
            expired++;
        }
        return expired;
    }

    // ---- helpers -----------------------------------------------------------------------------------
    private boolean mayDecide(Employee approver, ApprovalRequest ar) {
        if (approver.role() == Role.ADMIN) return true;
        if (ar.assignedApproverId() != null) return approver.id().equals(ar.assignedApproverId());
        return approver.role().atLeast(ar.requiredRole());
    }

    private Employee usableManager(Employee requester) {
        Employee m = store.employee(requester.managerId());
        if (m == null || m.id().equals(requester.id()) || !m.role().atLeast(Role.MANAGER)) return null;
        return m;
    }

    private ApprovalRule.Context context(Booking sample, int occurrences) {
        Employee requester = store.employee(sample.requesterId());
        Facility facility = store.facility(sample.facilityId());
        List<Equipment> equipment = sample.equipmentIds().stream().map(store::equipment).filter(Objects::nonNull).toList();
        return new ApprovalRule.Context(sample, requester, facility, equipment, occurrences);
    }

    private static String nullToEmpty(String s) { return s == null ? "" : s; }
}

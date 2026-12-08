package com.acme.facility.service;

import com.acme.facility.engine.AvailabilityService;
import com.acme.facility.engine.AvailabilityService.Alternative;
import com.acme.facility.engine.Conflict;
import com.acme.facility.engine.ConflictEngine;
import com.acme.facility.engine.ReservationIndex;
import com.acme.facility.engine.ResourceLocks;
import com.acme.facility.model.ApprovalRequest;
import com.acme.facility.model.AuditEntry.Action;
import com.acme.facility.model.Booking;
import com.acme.facility.model.Employee;
import com.acme.facility.model.Role;
import com.acme.facility.model.TimeSlot;
import com.acme.facility.store.DataStore;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Booking request, cancellation, rescheduling and housekeeping.
 *
 * Every state change that touches a calendar runs inside {@link ResourceLocks} for all resources involved, and
 * re-runs the conflict check inside the lock, so concurrent requests cannot both succeed for the same slot.
 */
public final class BookingService {

    public record BookingRequest(String requesterId, String purpose, String facilityId, List<String> equipmentIds,
                                 TimeSlot slot, int attendees) {
        public BookingRequest {
            equipmentIds = equipmentIds == null ? List.of() : List.copyOf(equipmentIds);
        }

        public ConflictEngine.Request toEngineRequest() {
            return new ConflictEngine.Request(requesterId, facilityId, equipmentIds, slot, attendees);
        }

        public List<String> resourceIds() {
            return toEngineRequest().resourceIds();
        }
    }

    public enum ConflictMode { ALL_OR_NOTHING, SKIP_CONFLICTS }

    public record Rejection(int index, BookingRequest request, List<Conflict> conflicts, List<Alternative> alternatives) {}

    public record BatchResult(List<Booking> created, List<Rejection> rejected, List<ApprovalRequest> approvals) {
        public boolean fullySuccessful() { return rejected.isEmpty(); }
    }

    /** Outcome of a single request or reschedule. */
    public record Result(boolean success, Booking booking, List<ApprovalRequest> approvals,
                         List<Conflict> conflicts, List<Alternative> alternatives) {
        public boolean needsApproval() { return success && !approvals.isEmpty(); }
    }

    public record HousekeepingResult(int completed, int expiredApprovals) {}

    private final DataStore store;
    private final ReservationIndex index;
    private final ResourceLocks locks;
    private final ConflictEngine engine;
    private final AvailabilityService availability;
    private final ApprovalService approvals;
    private final AuditService audit;
    private final CancellationPolicy cancellationPolicy;
    private final Clock clock;

    public BookingService(DataStore store, ReservationIndex index, ResourceLocks locks, ConflictEngine engine,
                          AvailabilityService availability, ApprovalService approvals, AuditService audit,
                          CancellationPolicy cancellationPolicy, Clock clock) {
        this.store = store;
        this.index = index;
        this.locks = locks;
        this.engine = engine;
        this.availability = availability;
        this.approvals = approvals;
        this.audit = audit;
        this.cancellationPolicy = cancellationPolicy;
        this.clock = clock;
    }

    // =====================================================================================================
    // Request
    // =====================================================================================================

    public Result request(BookingRequest req) {
        BatchResult r = placeAll(List.of(req), null, ConflictMode.ALL_OR_NOTHING);
        if (r.rejected().isEmpty()) {
            Booking b = r.created().get(0);
            return new Result(true, b, r.approvals(), List.of(), List.of());
        }
        Rejection rej = r.rejected().get(0);
        return new Result(false, null, List.of(), rej.conflicts(), rej.alternatives());
    }

    /**
     * Atomically places a batch of bookings (used for single requests and for recurring series).
     * ALL_OR_NOTHING: if any item conflicts, nothing is booked. SKIP_CONFLICTS: conflicting items are reported
     * and the rest is booked.
     */
    public BatchResult placeAll(List<BookingRequest> reqs, String seriesId, ConflictMode mode) {
        if (reqs.isEmpty()) return new BatchResult(List.of(), List.of(), List.of());

        Set<String> resourceIds = new TreeSet<>();
        for (BookingRequest r : reqs) resourceIds.addAll(r.resourceIds());

        List<Booking> accepted = new ArrayList<>();
        List<ApprovalRequest> routed = new ArrayList<>();
        List<Rejection> rejections = new ArrayList<>();

        locks.withLocks(resourceIds, () -> {
            for (int i = 0; i < reqs.size(); i++) {
                BookingRequest r = reqs.get(i);
                boolean enforceAdvance = !(seriesId != null && i > 0);
                List<Conflict> conflicts = engine.check(r.toEngineRequest(), null, enforceAdvance);
                if (conflicts.isEmpty()) {
                    Booking b = new Booking(store.nextId("BK"), r.requesterId(), r.purpose(), r.facilityId(),
                            r.equipmentIds(), r.attendees(), r.slot(), seriesId, i + 1, clock.instant());
                    index.add(b); // reserve immediately so later items of the same batch see it
                    accepted.add(b);
                } else {
                    rejections.add(new Rejection(i, r, conflicts, List.of()));
                }
            }
            if (mode == ConflictMode.ALL_OR_NOTHING && !rejections.isEmpty()) {
                accepted.forEach(index::remove); // roll back
                accepted.clear();
                return;
            }
            for (Booking b : accepted) {
                store.put(b);
                audit.record(b.requesterId(), Action.BOOKING_REQUESTED, "BOOKING", b.id(),
                        b.slot() + " " + (b.facilityId() == null ? "" : b.facilityId()) + " " + b.equipmentIds()
                                + (seriesId != null ? " series " + seriesId + " #" + b.occurrence() : ""));
            }
            routed.addAll(approvals.route(accepted));
        });

        // Denied attempts are audited and given alternatives outside the critical section.
        List<Rejection> enriched = new ArrayList<>();
        for (Rejection rej : rejections) {
            List<Alternative> alts = availability.suggest(rej.request().toEngineRequest(), 3);
            enriched.add(new Rejection(rej.index(), rej.request(), rej.conflicts(), alts));
            audit.record(rej.request().requesterId(), Action.REQUEST_DENIED, "REQUEST", "-",
                    rej.request().slot() + " " + rej.request().resourceIds() + " -> " + summarise(rej.conflicts()));
        }
        return new BatchResult(List.copyOf(accepted), enriched, List.copyOf(routed));
    }

    // =====================================================================================================
    // Cancellation
    // =====================================================================================================

    /** Cancels one booking; its room and equipment are released immediately. */
    public Booking cancel(String bookingId, String actorId, String reason) {
        Booking b = requireBooking(bookingId);
        Employee actor = requireEmployee(actorId);
        return locks.withLocks(b.resourceIds(), () -> {
            CancellationPolicy.Decision d = cancellationPolicy.evaluate(b, actor, LocalDateTime.now(clock));
            if (!d.allowed()) throw new PlatformException(d.reason());
            b.cancel(actorId, reason, d.late(), clock.instant());
            index.remove(b);
            approvals.onBookingsClosed(List.of(b), actorId);
            audit.record(actorId, Action.BOOKING_CANCELLED, "BOOKING", b.id(),
                    (d.late() ? "LATE (< " + cancellationPolicy.freeCancellationHours() + "h before start) " : "")
                            + (reason == null ? "" : reason));
            return b;
        });
    }

    /** Cancels every not-yet-started occurrence of a series. */
    public List<Booking> cancelSeries(String seriesId, String actorId, String reason) {
        LocalDateTime now = LocalDateTime.now(clock);
        List<Booking> cancelled = new ArrayList<>();
        for (Booking b : store.bookingsOfSeries(seriesId)) {
            if (b.status().holdsResources() && b.slot().start().isAfter(now)) {
                cancelled.add(cancel(b.id(), actorId, reason));
            }
        }
        return cancelled;
    }

    // =====================================================================================================
    // Reschedule
    // =====================================================================================================

    /**
     * Moves a booking to another slot. The booking is re-checked against everything except itself; if the move
     * triggers approval rules it did not trigger before (for example it became a long booking) it goes back to
     * PENDING_APPROVAL, so a short booking cannot be stretched into a long one to bypass approval.
     */
    public Result reschedule(String bookingId, TimeSlot newSlot, String actorId) {
        Booking b = requireBooking(bookingId);
        Employee actor = requireEmployee(actorId);
        boolean owner = b.requesterId().equals(actorId);
        if (!owner && !actor.role().atLeast(Role.FACILITY_TEAM)) {
            throw new PlatformException(actor.name() + " may not reschedule booking " + b.id());
        }
        if (!b.status().holdsResources()) {
            throw new PlatformException("Booking " + b.id() + " is " + b.status() + " and cannot be rescheduled");
        }
        if (!b.slot().start().isAfter(LocalDateTime.now(clock))) {
            throw new PlatformException("Booking " + b.id() + " has already started");
        }

        AtomicReference<List<Conflict>> failure = new AtomicReference<>(List.of());
        Result result = locks.withLocks(b.resourceIds(), () -> {
            ConflictEngine.Request req = new ConflictEngine.Request(b.requesterId(), b.facilityId(),
                    b.equipmentIds(), newSlot, b.attendees());
            List<Conflict> conflicts = engine.check(req, b.id(), b.seriesId() == null);
            if (!conflicts.isEmpty()) {
                failure.set(conflicts);
                return null;
            }
            Set<String> before = approvals.matchedRuleIds(b, 1);
            TimeSlot old = b.slot();
            index.remove(b);
            b.reschedule(newSlot, clock.instant());
            index.add(b);
            audit.record(actorId, Action.BOOKING_RESCHEDULED, "BOOKING", b.id(), old + " -> " + newSlot);

            List<ApprovalRequest> routed = List.of();
            Set<String> after = approvals.matchedRuleIds(b, 1);
            if (b.status() == Booking.Status.CONFIRMED && !before.containsAll(after)) {
                b.transition(Booking.Status.PENDING_APPROVAL, clock.instant());
                routed = approvals.route(List.of(b));
            }
            return new Result(true, b, routed, List.of(), List.of());
        });

        if (result != null) return result;
        List<Alternative> alts = availability.suggest(new ConflictEngine.Request(b.requesterId(), b.facilityId(),
                b.equipmentIds(), newSlot, b.attendees()), 3);
        audit.record(actorId, Action.REQUEST_DENIED, "BOOKING", b.id(),
                "Reschedule to " + newSlot + " denied: " + summarise(failure.get()));
        return new Result(false, b, List.of(), failure.get(), alts);
    }

    // =====================================================================================================
    // Housekeeping
    // =====================================================================================================

    /** Marks finished bookings COMPLETED (freeing index memory) and expires approvals nobody decided in time. */
    public HousekeepingResult housekeeping() {
        LocalDateTime now = LocalDateTime.now(clock);
        int expired = approvals.expireStale();
        int completed = 0;
        for (Booking b : new ArrayList<>(store.bookings())) {
            if (b.status() == Booking.Status.CONFIRMED && !b.slot().end().isAfter(now)) {
                completed += locks.withLocks(b.resourceIds(), () -> {
                    if (b.status() != Booking.Status.CONFIRMED) return 0;
                    b.transition(Booking.Status.COMPLETED, clock.instant());
                    index.remove(b);
                    audit.record("SYSTEM", Action.BOOKING_COMPLETED, "BOOKING", b.id(), "Meeting finished");
                    return 1;
                });
            }
        }
        return new HousekeepingResult(completed, expired);
    }

    // =====================================================================================================
    // Queries
    // =====================================================================================================

    public Booking get(String id) { return requireBooking(id); }

    public List<Booking> forEmployee(String employeeId) {
        return store.bookings().stream()
                .filter(b -> b.requesterId().equals(employeeId))
                .sorted(java.util.Comparator.comparing(b -> b.slot().start()))
                .toList();
    }

    // ---- helpers -----------------------------------------------------------------------------------
    private Booking requireBooking(String id) {
        Booking b = store.booking(id);
        if (b == null) throw new PlatformException("Unknown booking " + id);
        return b;
    }

    private Employee requireEmployee(String id) {
        Employee e = store.employee(id);
        if (e == null) throw new PlatformException("Unknown employee " + id);
        return e;
    }

    private static String summarise(List<Conflict> conflicts) {
        return conflicts.stream().map(c -> c.type().toString()).distinct().toList().toString();
    }
}

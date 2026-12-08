package com.acme.facility;

import com.acme.facility.engine.AvailabilityService;
import com.acme.facility.engine.AvailabilityService.Alternative;
import com.acme.facility.engine.Conflict;
import com.acme.facility.engine.ConflictEngine;
import com.acme.facility.model.ApprovalRequest;
import com.acme.facility.model.AuditEntry;
import com.acme.facility.model.Block;
import com.acme.facility.model.Booking;
import com.acme.facility.model.BookingRules;
import com.acme.facility.model.Employee;
import com.acme.facility.model.Equipment;
import com.acme.facility.model.Facility;
import com.acme.facility.model.RecurrenceRule;
import com.acme.facility.model.ResourceStatus;
import com.acme.facility.model.Role;
import com.acme.facility.model.TimeSlot;
import com.acme.facility.service.AnalyticsService;
import com.acme.facility.service.BookingService.BookingRequest;
import com.acme.facility.service.BookingService.ConflictMode;
import com.acme.facility.service.BookingService.Result;
import com.acme.facility.service.PlatformException;
import com.acme.facility.service.RecurringBookingService.SeriesRequest;
import com.acme.facility.service.RecurringBookingService.SeriesResult;
import com.acme.facility.util.MutableClock;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Dependency-free test runner (no JUnit needed): run with {@code java -cp out/main:out/test com.acme.facility.TestRunner}. */
public final class TestRunner {

    interface Body { void run() throws Exception; }

    private static final Map<String, Body> TESTS = new LinkedHashMap<>();

    // =========================================================================================================
    // Fixture: a tiny organisation. Clock = Thu 26-Nov-2026 15:10. Dec 1 is a Tuesday, Dec 5 a Saturday.
    // =========================================================================================================
    static final class Fx {
        final MutableClock clock = new MutableClock(LocalDateTime.of(2026, 11, 26, 15, 10), ZoneId.of("Asia/Kolkata"));
        final Platform p = Platform.withDefaults(clock);

        Fx() {
            BookingRules std = BookingRules.standard();
            emp("ADM", Role.ADMIN, null);
            emp("FAC", Role.FACILITY_TEAM, null);
            emp("MGR", Role.MANAGER, null);
            emp("MGR2", Role.MANAGER, "MGR");
            emp("EMP1", Role.EMPLOYEE, "MGR");
            emp("EMP2", Role.EMPLOYEE, "MGR");
            emp("EMP3", Role.EMPLOYEE, "MGR");
            emp("LONER", Role.EMPLOYEE, null);
            p.store.put(new Facility("R1", "Room One", "O1", 1, Facility.Kind.MEETING_ROOM, 10, std));                   // buffer 10
            p.store.put(new Facility("R2", "Room Two", "O1", 1, Facility.Kind.MEETING_ROOM, 4, std.withBuffer(0).withMaxDuration(120)));
            p.store.put(new Facility("HALL", "Hall", "O1", 2, Facility.Kind.CONFERENCE_HALL, 30, std));
            p.store.put(new Facility("BOARD", "Boardroom", "O1", 3, Facility.Kind.BOARDROOM, 12, std.withMinRole(Role.MANAGER).withApproval(true)));
            p.store.put(new Facility("R3", "Room Three", "O2", 1, Facility.Kind.MEETING_ROOM, 6, std));
            p.store.put(new Equipment("FIX1", "Installed projector", Equipment.Type.PROJECTOR, "O1", "R1"));
            p.store.put(new Equipment("P1", "Portable projector 1", Equipment.Type.PROJECTOR, "O1", null));
            p.store.put(new Equipment("P2", "Portable projector 2", Equipment.Type.PROJECTOR, "O1", null));
            p.store.put(new Equipment("PX", "Microphone O2", Equipment.Type.MICROPHONE, "O2", null));
        }

        void emp(String id, Role r, String mgr) {
            p.store.put(new Employee(id, id, id + "@x", "D", r, mgr, "O1"));
        }

        Result book(String who, String room, List<String> eq, TimeSlot s, int attendees) {
            return p.bookings.request(new BookingRequest(who, "t", room, eq, s, attendees));
        }

        Result book(String who, String room, TimeSlot s) {
            return book(who, room, List.of(), s, 2);
        }
    }

    static TimeSlot s(int month, int day, int h1, int m1, int h2, int m2) {
        return new TimeSlot(LocalDateTime.of(2026, month, day, h1, m1), LocalDateTime.of(2026, month, day, h2, m2));
    }

    static TimeSlot dec(int day, int h1, int m1, int h2, int m2) { return s(12, day, h1, m1, h2, m2); }

    static boolean has(List<Conflict> cs, Conflict.Type t) { return cs.stream().anyMatch(c -> c.type() == t); }

    static void check(boolean cond, String msg) { if (!cond) throw new AssertionError(msg); }

    static void eq(Object expected, Object actual, String msg) {
        if (!java.util.Objects.equals(expected, actual)) throw new AssertionError(msg + " - expected <" + expected + "> but was <" + actual + ">");
    }

    static void denied(String msg, Body b) {
        try { b.run(); } catch (PlatformException e) { return; } catch (Exception e) { throw new AssertionError(msg + " threw " + e); }
        throw new AssertionError(msg + " should have been denied");
    }

    // =========================================================================================================
    // Tests
    // =========================================================================================================
    static void register() {
        TESTS.put("TimeSlot is half-open: back-to-back slots do not overlap", () -> {
            check(!dec(1, 10, 0, 11, 0).overlaps(dec(1, 11, 0, 12, 0)), "adjacent slots must not overlap");
            check(dec(1, 10, 0, 11, 0).overlaps(dec(1, 10, 30, 11, 30)), "partial overlap");
            check(dec(1, 9, 0, 12, 0).overlaps(dec(1, 10, 0, 11, 0)), "containment");
            eq(30L, dec(1, 10, 0, 11, 0).overlapMinutes(dec(1, 10, 30, 12, 0)), "overlap minutes");
            try { dec(1, 11, 0, 10, 0); throw new AssertionError("negative slot accepted"); } catch (IllegalArgumentException expected) { }
        });

        TESTS.put("Overlapping request for the same room is rejected with the conflicting booking id", () -> {
            Fx f = new Fx();
            Result a = f.book("EMP1", "R1", dec(1, 10, 0, 11, 0));
            check(a.success() && a.booking().status() == Booking.Status.CONFIRMED, "first booking confirmed");
            Result b = f.book("EMP2", "R1", dec(1, 10, 30, 11, 30));
            check(!b.success(), "overlap must fail");
            check(has(b.conflicts(), Conflict.Type.ROOM_BOOKED), "ROOM_BOOKED expected");
            eq(a.booking().id(), b.conflicts().get(0).conflictingBookingId(), "conflicting booking id");
            check(f.book("EMP2", "R1", dec(1, 12, 0, 13, 0)).success(), "a non-overlapping slot is fine");
        });

        TESTS.put("Turnaround buffer applies per room (R1 = 10 min, R2 = none)", () -> {
            Fx f = new Fx();
            f.book("EMP1", "R1", dec(1, 10, 0, 11, 0));
            check(!f.book("EMP2", "R1", dec(1, 11, 0, 12, 0)).success(), "no gap -> rejected on a buffered room");
            check(!f.book("EMP2", "R1", dec(1, 8, 55, 9, 55)).success(), "buffer also applies before");
            check(f.book("EMP2", "R1", dec(1, 11, 10, 12, 0)).success(), "exact buffer is allowed");
            f.book("EMP1", "R2", dec(1, 10, 0, 11, 0));
            check(f.book("EMP2", "R2", dec(1, 11, 0, 12, 0)).success(), "back-to-back is fine without buffer");
        });

        TESTS.put("Equipment double booking is detected across different rooms", () -> {
            Fx f = new Fx();
            check(f.book("EMP1", "R1", List.of("P1"), dec(1, 10, 0, 11, 0), 4).success(), "first");
            Result r = f.book("EMP2", "R2", List.of("P1"), dec(1, 10, 30, 11, 30), 3);
            check(!r.success() && has(r.conflicts(), Conflict.Type.EQUIPMENT_BOOKED), "projector P1 is taken");
            check(f.book("EMP2", "R2", List.of("P2"), dec(1, 10, 30, 11, 30), 3).success(), "P2 is free");
            check(f.book("EMP3", null, List.of("P1"), dec(1, 11, 0, 12, 0), 1).success(), "equipment-only booking after P1 returns");
        });

        TESTS.put("Fixed equipment is bound to its room; portable equipment must be in the same office", () -> {
            Fx f = new Fx();
            check(has(f.book("EMP1", "R2", List.of("FIX1"), dec(1, 10, 0, 11, 0), 2).conflicts(),
                    Conflict.Type.FIXED_EQUIPMENT_NOT_SEPARATE), "installed projector cannot leave R1");
            check(f.book("EMP1", "R1", List.of("FIX1"), dec(1, 10, 0, 11, 0), 2).success(), "installed projector with its room");
            check(has(f.book("EMP2", "R1", List.of("PX"), dec(1, 13, 0, 14, 0), 2).conflicts(),
                    Conflict.Type.EQUIPMENT_LOCATION_MISMATCH), "microphone from O2 in an O1 room");
        });

        TESTS.put("Maintenance windows and blocked slots prevent booking; removing the block frees the slot", () -> {
            Fx f = new Fx();
            var br = f.p.admin.addBlock("R1", dec(2, 8, 0, 20, 0), Block.Type.MAINTENANCE, "Painting", "FAC", false);
            check(has(f.book("EMP1", "R1", dec(2, 10, 0, 11, 0)).conflicts(), Conflict.Type.MAINTENANCE), "maintenance");
            check(f.book("EMP1", "R1", dec(3, 10, 0, 11, 0)).success(), "other day unaffected");
            f.p.admin.addBlock("R2", dec(2, 13, 0, 14, 0), Block.Type.BLOCKED, "CEO offsite", "FAC", false);
            check(has(f.book("EMP1", "R2", dec(2, 13, 30, 14, 30)).conflicts(), Conflict.Type.BLOCKED_SLOT), "blocked slot");
            f.p.admin.removeBlock(br.block().id(), "FAC");
            check(f.book("EMP1", "R1", dec(2, 10, 0, 11, 0)).success(), "slot free after block removal");
            denied("employee adding a block", () -> f.p.admin.addBlock("R1", dec(4, 8, 0, 9, 0), Block.Type.BLOCKED, "x", "EMP1", false));
        });

        TESTS.put("Adding maintenance over existing bookings reports and can cancel the affected ones", () -> {
            Fx f = new Fx();
            Booking b = f.book("EMP1", "R1", dec(4, 9, 0, 10, 0)).booking();
            var res = f.p.admin.addBlock("R1", dec(4, 8, 0, 20, 0), Block.Type.MAINTENANCE, "HVAC", "FAC", true);
            eq(1, res.affected().size(), "affected");
            eq(Booking.Status.CANCELLED, b.status(), "booking cancelled");
            check(!b.lateCancellation(), "staff-initiated cancellation is never 'late'");
            eq(0, f.p.index.size("R1"), "calendar is empty again");
        });

        TESTS.put("Facility status UNDER_MAINTENANCE blocks bookings until reactivated", () -> {
            Fx f = new Fx();
            f.p.admin.setFacilityStatus("R1", ResourceStatus.UNDER_MAINTENANCE, "FAC");
            check(has(f.book("EMP1", "R1", dec(1, 10, 0, 11, 0)).conflicts(), Conflict.Type.RESOURCE_UNAVAILABLE), "unavailable");
            f.p.admin.setFacilityStatus("R1", ResourceStatus.ACTIVE, "FAC");
            check(f.book("EMP1", "R1", dec(1, 10, 0, 11, 0)).success(), "available again");
            f.p.admin.setEquipmentStatus("P1", ResourceStatus.UNDER_MAINTENANCE, "FAC");
            check(has(f.book("EMP2", "R2", List.of("P1"), dec(1, 15, 0, 16, 0), 2).conflicts(), Conflict.Type.RESOURCE_UNAVAILABLE), "broken projector");
        });

        TESTS.put("Basic validation: past, hours, weekend, duration, capacity, permission, advance limit", () -> {
            Fx f = new Fx();
            check(has(f.book("EMP1", "R1", s(11, 26, 9, 0, 10, 0)).conflicts(), Conflict.Type.IN_PAST), "in the past");
            check(has(f.book("EMP1", "R1", dec(5, 10, 0, 11, 0)).conflicts(), Conflict.Type.CLOSED_DAY), "Saturday");
            check(has(f.book("EMP1", "R1", dec(1, 7, 0, 8, 0)).conflicts(), Conflict.Type.OUTSIDE_OPERATING_HOURS), "before opening");
            check(has(f.book("EMP1", "R1", dec(1, 19, 30, 20, 30)).conflicts(), Conflict.Type.OUTSIDE_OPERATING_HOURS), "after closing");
            check(has(f.book("EMP1", "R1", new TimeSlot(LocalDateTime.of(2026, 12, 1, 19, 0), LocalDateTime.of(2026, 12, 2, 8, 30))).conflicts(),
                    Conflict.Type.OUTSIDE_OPERATING_HOURS), "overnight");
            check(has(f.book("EMP1", "R1", dec(1, 8, 0, 13, 0)).conflicts(), Conflict.Type.DURATION_EXCEEDED), "5 h > 4 h");
            check(has(f.book("EMP1", "R2", dec(1, 8, 0, 10, 30)).conflicts(), Conflict.Type.DURATION_EXCEEDED), "R2 max is 2 h");
            check(has(f.book("EMP1", "R1", List.of(), dec(1, 10, 0, 11, 0), 11).conflicts(), Conflict.Type.CAPACITY_EXCEEDED), "11 > 10 seats");
            check(has(f.book("EMP1", "BOARD", dec(1, 10, 0, 11, 0)).conflicts(), Conflict.Type.PERMISSION_DENIED), "boardroom needs MANAGER");
            check(has(f.book("EMP1", "R1", new TimeSlot(LocalDateTime.of(2027, 1, 15, 10, 0), LocalDateTime.of(2027, 1, 15, 11, 0))).conflicts(),
                    Conflict.Type.ADVANCE_LIMIT_EXCEEDED), "employee: 30 days ahead");
            check(f.book("MGR", "R1", new TimeSlot(LocalDateTime.of(2027, 1, 15, 10, 0), LocalDateTime.of(2027, 1, 15, 11, 0))).success(),
                    "manager: 60 days ahead is fine");
            check(has(f.book("NOBODY", "R1", dec(1, 10, 0, 11, 0)).conflicts(), Conflict.Type.PERMISSION_DENIED), "unknown employee");
        });

        TESTS.put("Multiple violations are all reported together", () -> {
            Fx f = new Fx();
            Result r = f.book("EMP1", "R1", List.of(), dec(5, 7, 0, 13, 0), 50);
            check(r.conflicts().size() >= 3, "expected several conflicts, got " + r.conflicts());
        });

        TESTS.put("Approval: pending request holds the slot; approval confirms; rejection releases", () -> {
            Fx f = new Fx();
            Result a = f.book("MGR", "BOARD", dec(2, 14, 0, 16, 0));
            eq(Booking.Status.PENDING_APPROVAL, a.booking().status(), "boardroom needs approval");
            eq(1, a.approvals().size(), "one approval request");
            eq(Role.FACILITY_TEAM, a.approvals().get(0).requiredRole(), "routed to facility team");
            check(!f.book("MGR2", "BOARD", dec(2, 14, 30, 15, 30)).success(), "pending booking still holds the slot");
            f.p.approvals.decide(a.approvals().get(0).id(), "FAC", true, "ok");
            eq(Booking.Status.CONFIRMED, a.booking().status(), "confirmed");

            Result b = f.book("MGR2", "BOARD", dec(3, 14, 0, 16, 0));
            f.p.approvals.decide(b.approvals().get(0).id(), "FAC", false, "reserved");
            eq(Booking.Status.REJECTED, b.booking().status(), "rejected");
            eq(0, f.p.index.active("BOARD").stream().filter(x -> x.id().equals(b.booking().id())).count() > 0 ? 1 : 0, "slot released");
            check(f.book("MGR", "BOARD", dec(3, 14, 0, 16, 0)).success(), "same slot can be requested again");
        });

        TESTS.put("Approval authority: no self-approval, wrong role, double decision", () -> {
            Fx f = new Fx();
            Result a = f.book("MGR", "BOARD", dec(2, 14, 0, 16, 0));
            String id = a.approvals().get(0).id();
            denied("self approval", () -> f.p.approvals.decide(id, "MGR", true, ""));
            denied("peer manager", () -> f.p.approvals.decide(id, "MGR2", true, ""));
            denied("employee", () -> f.p.approvals.decide(id, "EMP1", true, ""));
            f.p.approvals.decide(id, "ADM", true, "admin may decide");
            denied("second decision", () -> f.p.approvals.decide(id, "FAC", false, ""));
        });

        TESTS.put("Approval routing: manager rules go to the line manager, escalate without one, staff bypass", () -> {
            Fx f = new Fx();
            Result long1 = f.book("EMP1", "R1", dec(1, 9, 0, 13, 0));            // 4 h -> MANAGER rule
            eq(Role.MANAGER, long1.approvals().get(0).requiredRole(), "manager level");
            eq("MGR", long1.approvals().get(0).assignedApproverId(), "line manager");
            denied("other manager", () -> f.p.approvals.decide(long1.approvals().get(0).id(), "MGR2", true, ""));
            f.p.approvals.decide(long1.approvals().get(0).id(), "MGR", true, "");
            eq(Booking.Status.CONFIRMED, long1.booking().status(), "approved by line manager");

            Result long2 = f.book("LONER", "R2", List.of(), dec(2, 9, 0, 11, 0), 2);   // 2h, no rule
            eq(Booking.Status.CONFIRMED, long2.booking().status(), "short booking needs nothing");
            Result long3 = f.book("LONER", "R1", dec(2, 9, 0, 13, 0));                  // MANAGER rule but no manager
            eq(Role.FACILITY_TEAM, long3.approvals().get(0).requiredRole(), "escalated");
            check(long3.approvals().get(0).assignedApproverId() == null, "any facility team member");

            Result fac = f.book("FAC", "BOARD", dec(4, 9, 0, 11, 0));
            eq(Booking.Status.CONFIRMED, fac.booking().status(), "facility team never needs approval");
            Result hall = f.book("EMP1", "HALL", List.of(), dec(4, 9, 0, 11, 0), 25);
            eq(Booking.Status.PENDING_APPROVAL, hall.booking().status(), "capacity >= 20 needs approval");
        });

        TESTS.put("Multiple matching rules create one request per approver role; all must approve", () -> {
            Fx f = new Fx();
            Result r = f.book("EMP1", "HALL", List.of(), dec(2, 9, 0, 13, 0), 25);     // capacity + long
            eq(2, r.approvals().size(), "two approvers");
            f.p.approvals.decide(r.approvals().stream().filter(a -> a.requiredRole() == Role.MANAGER).findFirst().get().id(), "MGR", true, "");
            eq(Booking.Status.PENDING_APPROVAL, r.booking().status(), "still waiting for facility team");
            f.p.approvals.decide(r.approvals().stream().filter(a -> a.requiredRole() == Role.FACILITY_TEAM).findFirst().get().id(), "FAC", true, "");
            eq(Booking.Status.CONFIRMED, r.booking().status(), "confirmed after both");
        });

        TESTS.put("Cancellation: owner/staff only, immediate release, late flag, no cancel after start", () -> {
            Fx f = new Fx();
            Booking b = f.book("EMP1", "R1", dec(1, 10, 0, 11, 0)).booking();
            denied("stranger cancels", () -> f.p.bookings.cancel(b.id(), "EMP2", "x"));
            Booking c = f.p.bookings.cancel(b.id(), "EMP1", "changed plans");
            eq(Booking.Status.CANCELLED, c.status(), "cancelled");
            check(!c.lateCancellation(), "5 days ahead is free");
            check(f.book("EMP2", "R1", dec(1, 10, 0, 11, 0)).success(), "room immediately bookable again");
            denied("double cancel", () -> f.p.bookings.cancel(b.id(), "EMP1", "again"));

            Booking soon = f.book("EMP1", "R2", s(11, 27, 9, 0, 10, 0)).booking();      // 17h 50m away
            check(f.p.bookings.cancel(soon.id(), "EMP1", "late").lateCancellation(), "< 24h is late");
            Booking soon2 = f.book("EMP1", "R2", s(11, 27, 11, 0, 12, 0)).booking();
            check(!f.p.bookings.cancel(soon2.id(), "FAC", "room needed").lateCancellation(), "staff cancellation not late");

            Booking running = f.book("EMP1", "R2", s(11, 27, 13, 0, 14, 0)).booking();
            f.clock.set(LocalDateTime.of(2026, 11, 27, 13, 30));
            denied("cancel after start", () -> f.p.bookings.cancel(running.id(), "EMP1", "x"));
        });

        TESTS.put("Reschedule: conflict re-check excludes itself; stretching a booking triggers approval", () -> {
            Fx f = new Fx();
            Booking a = f.book("EMP1", "R1", dec(1, 10, 0, 11, 0)).booking();
            f.book("EMP2", "R1", dec(1, 11, 10, 12, 10));
            Result nok = f.p.bookings.reschedule(a.id(), dec(1, 11, 0, 12, 0), "EMP1");
            check(!nok.success() && has(nok.conflicts(), Conflict.Type.ROOM_BOOKED), "clash");
            eq(dec(1, 10, 0, 11, 0), a.slot(), "unchanged after failed reschedule");
            Result self = f.p.bookings.reschedule(a.id(), dec(1, 10, 15, 11, 0), "EMP1");
            check(self.success(), "shifting within own slot must not conflict with itself");
            Result ok = f.p.bookings.reschedule(a.id(), dec(1, 14, 0, 15, 0), "EMP1");
            check(ok.success() && ok.booking().slot().equals(dec(1, 14, 0, 15, 0)), "moved");
            check(f.book("EMP3", "R1", dec(1, 9, 30, 10, 30)).success(), "old slot released");
            Result stretch = f.p.bookings.reschedule(a.id(), dec(1, 14, 0, 18, 0), "EMP1");
            check(stretch.success() && stretch.booking().status() == Booking.Status.PENDING_APPROVAL, "now a 4h booking -> approval");
            check(!stretch.approvals().isEmpty(), "approval routed");
            denied("stranger reschedules", () -> f.p.bookings.reschedule(a.id(), dec(1, 14, 0, 15, 0), "EMP3"));
        });

        TESTS.put("Recurrence expansion: daily, weekly (multi-day, interval), monthly clamping, until", () -> {
            LocalDate mon = LocalDate.of(2026, 12, 7);
            List<LocalDate> w = RecurrenceRule.weekly(1, Set.of(DayOfWeek.MONDAY), 8).dates(mon);
            eq(8, w.size(), "weekly count");
            check(w.stream().allMatch(d -> d.getDayOfWeek() == DayOfWeek.MONDAY), "all Mondays");
            eq(LocalDate.of(2027, 1, 25), w.get(7), "8th Monday");
            List<LocalDate> mw = RecurrenceRule.weekly(2, Set.of(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY), 6).dates(mon);
            eq(List.of(LocalDate.of(2026, 12, 7), LocalDate.of(2026, 12, 9), LocalDate.of(2026, 12, 21),
                    LocalDate.of(2026, 12, 23), LocalDate.of(2027, 1, 4), LocalDate.of(2027, 1, 6)), mw, "bi-weekly Mon+Wed");
            eq(List.of(LocalDate.of(2026, 12, 7), LocalDate.of(2026, 12, 9), LocalDate.of(2026, 12, 11), LocalDate.of(2026, 12, 13)),
                    RecurrenceRule.daily(2, 4).dates(mon), "every other day");
            eq(List.of(LocalDate.of(2027, 1, 31), LocalDate.of(2027, 2, 28), LocalDate.of(2027, 3, 31)),
                    RecurrenceRule.monthly(1, 3).dates(LocalDate.of(2027, 1, 31)), "monthly clamps to month end without drifting");
            eq(3, new RecurrenceRule(RecurrenceRule.Frequency.WEEKLY, 1, Set.of(), LocalDate.of(2026, 12, 21), null).dates(mon).size(), "until is inclusive");
            try { new RecurrenceRule(RecurrenceRule.Frequency.DAILY, 1, Set.of(), null, null); throw new AssertionError("open-ended rule accepted"); }
            catch (IllegalArgumentException expected) { }
        });

        TESTS.put("Recurring series: preview shows conflicts, ALL_OR_NOTHING books nothing, SKIP_CONFLICTS books the rest", () -> {
            Fx f = new Fx();
            f.book("EMP2", "R2", dec(21, 9, 30, 10, 0));
            BookingRequest first = new BookingRequest("MGR", "standup", "R2", List.of(), dec(7, 9, 30, 10, 0), 4);
            RecurrenceRule rule = RecurrenceRule.weekly(1, Set.of(DayOfWeek.MONDAY), 8);
            var prev = f.p.recurring.preview(new SeriesRequest(first, rule, ConflictMode.ALL_OR_NOTHING));
            eq(8, prev.occurrences().size(), "8 occurrences");
            eq(1L, prev.conflictCount(), "one conflict");
            eq(3, prev.occurrences().stream().filter(o -> !o.available()).findFirst().get().index(), "third occurrence");
            eq(1, f.p.index.size("R2"), "preview books nothing");

            SeriesResult strict = f.p.recurring.create(new SeriesRequest(first, rule, ConflictMode.ALL_OR_NOTHING));
            eq(0, strict.created().size(), "all-or-nothing");
            eq(1, f.p.index.size("R2"), "rolled back completely");

            SeriesResult lenient = f.p.recurring.create(new SeriesRequest(first, rule, ConflictMode.SKIP_CONFLICTS));
            eq(7, lenient.created().size(), "booked the free ones");
            eq(1, lenient.skipped().size(), "skipped one");
            check(lenient.created().stream().allMatch(b -> lenient.seriesId().equals(b.seriesId())), "shared series id");
            eq(8, f.p.index.size("R2"), "7 + the pre-existing one");
            eq(7, f.p.recurring.cancelSeries(lenient.seriesId(), "MGR", "moved").size(), "series cancelled");
            eq(1, f.p.index.size("R2"), "series released");
        });

        TESTS.put("Recurring series: role limits and one approval request for a long series", () -> {
            Fx f = new Fx();
            SeriesResult tooLong = f.p.recurring.create(new SeriesRequest(
                    new BookingRequest("EMP1", "x", "R2", List.of(), dec(7, 9, 0, 9, 30), 2), RecurrenceRule.daily(1, 20), ConflictMode.ALL_OR_NOTHING));
            check(!tooLong.success() && !tooLong.errors().isEmpty(), "employees are limited to 12 occurrences");
            SeriesResult big = f.p.recurring.create(new SeriesRequest(
                    new BookingRequest("MGR", "x", "R2", List.of(), dec(7, 9, 0, 9, 30), 2),
                    RecurrenceRule.weekly(1, Set.of(DayOfWeek.MONDAY), 11), ConflictMode.ALL_OR_NOTHING));
            eq(11, big.created().size(), "11 bookings (later ones exempt from the advance limit)");
            eq(1, big.approvals().size(), "a single approval request covers the series");
            eq(11, big.approvals().get(0).bookingIds().size(), "request covers all occurrences");
            f.p.approvals.decide(big.approvals().get(0).id(), "FAC", true, "ok");
            check(big.created().stream().allMatch(b -> b.status() == Booking.Status.CONFIRMED), "whole series confirmed");
        });

        TESTS.put("Free slots honour hours, buffers, blocks and the current time", () -> {
            Fx f = new Fx();
            f.book("EMP1", "R1", dec(1, 10, 0, 11, 0));
            f.book("EMP1", "R1", dec(1, 14, 0, 15, 0));
            List<TimeSlot> free = f.p.availability.freeSlots("R1", LocalDate.of(2026, 12, 1), 30);
            eq(List.of(dec(1, 8, 0, 9, 50), dec(1, 11, 10, 13, 50), dec(1, 15, 10, 20, 0)), free, "free windows incl. 10 min buffers");
            eq(List.of(dec(1, 11, 10, 13, 50), dec(1, 15, 10, 20, 0)), f.p.availability.freeSlots("R1", LocalDate.of(2026, 12, 1), 120), "min length filter");
            check(f.p.availability.freeSlots("R1", LocalDate.of(2026, 12, 5), 30).isEmpty(), "closed on Saturday");
            List<TimeSlot> today = f.p.availability.freeSlots("R1", LocalDate.of(2026, 11, 26), 30);
            eq(s(11, 26, 15, 10, 20, 0), today.get(0), "today starts at 'now'");
            check(f.p.availability.isAvailable("R1", dec(1, 12, 0, 13, 0)), "isAvailable true");
            check(!f.p.availability.isAvailable("R1", dec(1, 11, 0, 12, 0)), "isAvailable false inside buffer");
        });

        TESTS.put("Alternatives: other rooms and nearby times are suggested and never conflict themselves", () -> {
            Fx f = new Fx();
            f.book("EMP1", "R1", dec(1, 10, 0, 11, 0));
            Result r = f.book("EMP2", "R1", dec(1, 10, 30, 11, 30));
            check(r.alternatives().stream().anyMatch(a -> a.kind() == Alternative.Kind.OTHER_ROOM), "has other-room suggestion");
            check(r.alternatives().stream().anyMatch(a -> a.kind() == Alternative.Kind.OTHER_TIME), "has other-time suggestion");
            for (Alternative a : r.alternatives()) {
                var req = new ConflictEngine.Request("EMP2", a.facilityId(), List.of(), a.slot(), 2);
                check(f.p.engine.check(req, null).isEmpty(), "suggestion must be bookable: " + a);
            }
        });

        TESTS.put("Room search by capacity, equipment and office (installed or portable)", () -> {
            Fx f = new Fx();
            var q = new AvailabilityService.Query("EMP1", "O1", dec(1, 10, 0, 11, 0), 3, Set.of(Equipment.Type.PROJECTOR));
            var rooms = f.p.availability.findRooms(q);
            List<String> ids = rooms.stream().map(o -> o.room().id()).toList();
            check(ids.contains("R1") && ids.contains("R2") && !ids.contains("R3"), "R1 (installed) and R2 (portable) in O1 only: " + ids);
            eq(List.of(), rooms.stream().filter(o -> o.room().id().equals("R1")).findFirst().get().portableEquipmentIds(), "R1 needs nothing extra");
            check(rooms.stream().filter(o -> o.room().id().equals("R2")).findFirst().get().portableEquipmentIds().size() == 1, "R2 needs one portable");
            eq("R2", rooms.get(0).room().id(), "best fit (fewest spare seats) first");
            f.book("EMP2", null, List.of("P1"), dec(1, 10, 0, 11, 0), 1);
            f.book("EMP2", null, List.of("P2"), dec(1, 10, 0, 11, 0), 1);
            check(f.p.availability.findRooms(q).stream().noneMatch(o -> o.room().id().equals("R2")), "no free projector -> R2 drops out");
        });

        TESTS.put("Audit trail records requests, decisions, changes and denials with actor and time", () -> {
            Fx f = new Fx();
            Booking b = f.book("EMP1", "R1", dec(1, 10, 0, 11, 0)).booking();
            f.clock.advance(Duration.ofMinutes(5));
            f.p.bookings.reschedule(b.id(), dec(1, 13, 0, 14, 0), "EMP1");
            f.clock.advance(Duration.ofMinutes(5));
            f.p.bookings.cancel(b.id(), "EMP1", "bye");
            List<AuditEntry> h = f.p.audit.history(b.id());
            eq(List.of(AuditEntry.Action.BOOKING_REQUESTED, AuditEntry.Action.BOOKING_CONFIRMED, AuditEntry.Action.BOOKING_RESCHEDULED,
                    AuditEntry.Action.BOOKING_CANCELLED), h.stream().map(AuditEntry::action).toList(), "lifecycle");
            check(h.stream().allMatch(e -> e.actorId() != null && e.at() != null), "actor + timestamp on every entry");
            for (int i = 1; i < h.size(); i++) check(h.get(i).seq() > h.get(i - 1).seq() && !h.get(i).at().isBefore(h.get(i - 1).at()), "ordered");
            int before = (int) f.p.audit.all().stream().filter(e -> e.action() == AuditEntry.Action.REQUEST_DENIED).count();
            f.book("EMP2", "R1", dec(5, 10, 0, 11, 0));
            int after = (int) f.p.audit.all().stream().filter(e -> e.action() == AuditEntry.Action.REQUEST_DENIED).count();
            eq(before + 1, after, "denied requests are audited too");
            check(!f.p.audit.byActor("EMP1").isEmpty(), "byActor works");
        });

        TESTS.put("Housekeeping completes finished meetings and expires approvals nobody decided", () -> {
            Fx f = new Fx();
            Booking done = f.book("EMP1", "R1", dec(1, 10, 0, 11, 0)).booking();
            Booking pending = f.book("MGR", "BOARD", dec(1, 14, 0, 15, 0)).booking();
            f.clock.set(LocalDateTime.of(2026, 12, 1, 12, 0));
            var hk = f.p.bookings.housekeeping();
            eq(1, hk.completed(), "one completed");
            eq(Booking.Status.COMPLETED, done.status(), "completed");
            eq(Booking.Status.PENDING_APPROVAL, pending.status(), "meeting hasn't started yet");
            f.clock.set(LocalDateTime.of(2026, 12, 1, 14, 5));
            f.p.bookings.housekeeping();
            eq(Booking.Status.REJECTED, pending.status(), "undecided request expired at start time");
            eq(ApprovalRequest.Status.EXPIRED, f.p.store.approvalsForBooking(pending.id()).get(0).status(), "approval expired");
        });

        TESTS.put("Analytics: utilisation, maintenance-adjusted availability, cancellation rate, peak demand", () -> {
            Fx f = new Fx();
            LocalDate d = LocalDate.of(2026, 12, 1);
            f.book("EMP1", "R1", List.of(), dec(1, 10, 0, 13, 0), 5);                  // 180 min of 720
            var rep = f.p.analytics.generate(d, d, 20);
            var r1 = rep.rooms().stream().filter(x -> x.id().equals("R1")).findFirst().get();
            eq(25.0, r1.utilizationPct(), "180 / 720");
            eq(1, r1.bookings(), "one booking");
            eq(50.0, r1.avgFillPct(), "5 of 10 seats");
            f.p.admin.addBlock("R1", dec(1, 14, 0, 18, 0), Block.Type.MAINTENANCE, "x", "FAC", false);
            f.p.admin.addBlock("R1", dec(1, 16, 0, 19, 0), Block.Type.BLOCKED, "overlapping block", "FAC", false);
            var r1b = f.p.analytics.generate(d, d, 20).rooms().stream().filter(x -> x.id().equals("R1")).findFirst().get();
            eq(420L, r1b.availableMinutes(), "720 - (14:00..19:00 = 300 min, overlap counted once) = 420");
        });

        TESTS.put("Analytics: cancellation rate, late cancellations, rankings", () -> {
            Fx f = new Fx();
            Booking keep = f.book("EMP1", "R1", s(11, 27, 14, 0, 15, 0)).booking();
            Booking gone = f.book("EMP2", "R2", s(11, 27, 10, 0, 11, 0)).booking();
            f.book("EMP2", "R2", s(11, 27, 12, 0, 13, 0));
            f.p.bookings.cancel(gone.id(), "EMP2", "x");
            LocalDate d = LocalDate.of(2026, 11, 27);
            var rep = f.p.analytics.generate(d, d, 20);
            var r2 = rep.rooms().stream().filter(x -> x.id().equals("R2")).findFirst().get();
            eq(1, r2.cancellations(), "one cancellation");
            eq(1, r2.lateCancellations(), "late");
            eq(50.0, r2.cancellationRatePct(), "1 of 2 requests that reached the room");
            eq(1, rep.totalLateCancellations(), "report total");
            check(AnalyticsService.toText(rep).contains("FACILITY UTILISATION REPORT"), "text report renders");
            check(AnalyticsService.toCsv(rep).lines().count() > 5, "csv renders");
            check(keep.status() == Booking.Status.CONFIRMED, "unrelated booking untouched");
        });

        TESTS.put("Concurrency: 64 threads race for one slot - exactly one wins", () -> {
            Fx f = new Fx();
            int n = 64;
            ExecutorService pool = Executors.newFixedThreadPool(n);
            CountDownLatch ready = new CountDownLatch(n);
            CountDownLatch go = new CountDownLatch(1);
            AtomicInteger wins = new AtomicInteger();
            List<Future<?>> fs = new ArrayList<>();
            String[] who = {"EMP1", "EMP2", "EMP3", "MGR", "MGR2"};
            for (int i = 0; i < n; i++) {
                final int k = i;
                fs.add(pool.submit(() -> {
                    ready.countDown();
                    try { go.await(); } catch (InterruptedException e) { return; }
                    if (f.book(who[k % who.length], "R1", List.of("P1"), dec(2, 10, 0, 11, 0), 3).success()) wins.incrementAndGet();
                }));
            }
            ready.await();
            go.countDown();
            for (Future<?> x : fs) x.get(30, TimeUnit.SECONDS);
            pool.shutdown();
            eq(1, wins.get(), "exactly one winner");
            eq(1, f.p.index.size("R1"), "one reservation on the room");
            eq(1, f.p.index.size("P1"), "one reservation on the projector");
        });

        TESTS.put("Concurrency: overlapping resource sets requested in opposite orders never deadlock", () -> {
            Fx f = new Fx();
            ExecutorService pool = Executors.newFixedThreadPool(16);
            List<Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < 400; i++) {
                final int k = i;
                fs.add(pool.submit(() -> {
                    List<String> eqs = k % 2 == 0 ? List.of("P1", "P2") : List.of("P2", "P1");
                    String room = k % 3 == 0 ? "R1" : k % 3 == 1 ? "R2" : null;
                    int h = 8 + (k % 10);
                    f.book("EMP" + (1 + k % 3), room, eqs, dec(1 + (k % 4), h, 0, h + 1, 0), 2);
                }));
            }
            for (Future<?> x : fs) x.get(30, TimeUnit.SECONDS);   // a deadlock would time out here
            pool.shutdown();
            assertNoOverlaps(f);
        });

        TESTS.put("Invariant fuzz: 4000 random requests, cancels, reschedules, decisions -> calendars stay consistent", () -> {
            Fx f = new Fx();
            Random rnd = new Random(7);
            String[] rooms = {"R1", "R2", "HALL", "BOARD", "R3", null};
            String[] gear = {"P1", "P2", "FIX1", "PX"};
            String[] people = {"EMP1", "EMP2", "EMP3", "MGR", "MGR2", "FAC", "LONER"};
            List<Booking> made = new ArrayList<>();
            List<ApprovalRequest> asked = new ArrayList<>();
            int ok = 0, denied = 0;
            for (int i = 0; i < 4000; i++) {
                int op = rnd.nextInt(10);
                try {
                    if (op <= 6) {
                        List<String> eqs = new ArrayList<>();
                        if (rnd.nextInt(3) == 0) eqs.add(gear[rnd.nextInt(gear.length)]);
                        int day = 1 + rnd.nextInt(4);
                        int start = 8 * 60 + 30 * rnd.nextInt(22);
                        int len = 30 * (1 + rnd.nextInt(8));
                        LocalDateTime st = LocalDateTime.of(2026, 12, day, start / 60, start % 60);
                        Result r = f.book(people[rnd.nextInt(people.length)], rooms[rnd.nextInt(rooms.length)], eqs,
                                new TimeSlot(st, st.plusMinutes(len)), 1 + rnd.nextInt(14));
                        if (r.success()) { ok++; made.add(r.booking()); asked.addAll(r.approvals()); } else denied++;
                    } else if (op == 7 && !made.isEmpty()) {
                        Booking b = made.get(rnd.nextInt(made.size()));
                        f.p.bookings.cancel(b.id(), b.requesterId(), "fuzz");
                    } else if (op == 8 && !made.isEmpty()) {
                        Booking b = made.get(rnd.nextInt(made.size()));
                        int start = 8 * 60 + 30 * rnd.nextInt(22);
                        LocalDateTime st = LocalDateTime.of(2026, 12, 1 + rnd.nextInt(4), start / 60, start % 60);
                        f.p.bookings.reschedule(b.id(), new TimeSlot(st, st.plusMinutes(30 * (1 + rnd.nextInt(6)))), b.requesterId());
                    } else if (op == 9 && !asked.isEmpty()) {
                        ApprovalRequest ar = asked.get(rnd.nextInt(asked.size()));
                        f.p.approvals.decide(ar.id(), "ADM", rnd.nextBoolean(), "fuzz");
                    }
                } catch (PlatformException expectedRuleViolation) {
                    // cancelling twice, deciding twice ... are legitimate rule violations; anything else fails the test
                }
            }
            check(ok > 200 && denied > 200, "fuzz should exercise both outcomes (ok=" + ok + ", denied=" + denied + ")");
            assertNoOverlaps(f);
        });
    }

    /** Brute-force check of the core invariant, independent of the index structure. */
    static void assertNoOverlaps(Fx f) {
        Map<String, List<Booking>> byResource = new LinkedHashMap<>();
        for (Booking b : f.p.store.bookings()) {
            if (!b.status().holdsResources()) continue;
            for (String rid : b.resourceIds()) byResource.computeIfAbsent(rid, k -> new ArrayList<>()).add(b);
        }
        for (var e : byResource.entrySet()) {
            List<Booking> l = e.getValue();
            l.sort(Comparator.comparing(b -> b.slot().start()));
            Facility room = f.p.store.facility(e.getKey());
            int buffer = room == null ? 0 : room.rules().bufferMinutes();
            for (int i = 1; i < l.size(); i++) {
                Booking prev = l.get(i - 1), cur = l.get(i);
                check(!cur.slot().start().isBefore(prev.slot().end().plusMinutes(buffer)),
                        "DOUBLE BOOKING on " + e.getKey() + ": " + prev + " vs " + cur);
            }
            Set<String> expected = new TreeSet<>();
            l.forEach(b -> expected.add(b.id()));
            Set<String> indexed = new TreeSet<>();
            f.p.index.active(e.getKey()).forEach(b -> indexed.add(b.id()));
            eq(expected, indexed, "index and store disagree for " + e.getKey());
        }
        for (String rid : List.of("R1", "R2", "HALL", "BOARD", "R3", "P1", "P2", "PX", "FIX1")) {
            if (!byResource.containsKey(rid)) eq(0, f.p.index.size(rid), "index has stale entries for " + rid);
        }
    }

    public static void main(String[] args) {
        register();
        int pass = 0, fail = 0;
        long t0 = System.nanoTime();
        for (var t : TESTS.entrySet()) {
            try {
                t.getValue().run();
                System.out.println("PASS  " + t.getKey());
                pass++;
            } catch (Throwable e) {
                System.out.println("FAIL  " + t.getKey() + "\n        -> " + e);
                fail++;
            }
        }
        System.out.printf("%n%d tests, %d passed, %d failed (%.1f s)%n", pass + fail, pass, fail, (System.nanoTime() - t0) / 1e9);
        if (fail > 0) System.exit(1);
    }
}

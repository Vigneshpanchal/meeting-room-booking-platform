package com.acme.facility.app;

import com.acme.facility.Platform;
import com.acme.facility.engine.Conflict;
import com.acme.facility.model.ApprovalRequest;
import com.acme.facility.model.Booking;
import com.acme.facility.model.BookingRules;
import com.acme.facility.model.Employee;
import com.acme.facility.model.Equipment;
import com.acme.facility.model.Equipment.Type;
import com.acme.facility.model.Facility;
import com.acme.facility.model.Facility.Kind;
import com.acme.facility.model.Role;
import com.acme.facility.model.TimeSlot;
import com.acme.facility.service.BookingService.BookingRequest;
import com.acme.facility.service.BookingService.Result;
import com.acme.facility.util.MutableClock;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Sample organisation (3 offices, 10 rooms, 17 equipment items, 17 employees) and a simulated booking history. */
public final class SeedData {

    public static final String A = "Bengaluru-Tower A";
    public static final String B = "Bengaluru-Tower B";
    public static final String H = "Hyderabad-HQ";

    private SeedData() {}

    public static void loadOrganisation(Platform p) {
        String sys = "E001";
        // ---- employees ---------------------------------------------------------------------------
        emp(p, "E001", "Priya Nair", "IT", Role.ADMIN, null, A);
        emp(p, "E010", "Ravi Kumar", "Facilities", Role.FACILITY_TEAM, null, A);
        emp(p, "E011", "Sneha Rao", "Facilities", Role.FACILITY_TEAM, null, H);
        emp(p, "E020", "Anil Mehta", "Engineering", Role.MANAGER, null, A);       // director: no manager above
        emp(p, "E021", "Kavita Iyer", "Engineering", Role.MANAGER, "E020", A);
        emp(p, "E022", "Rohit Shah", "Sales", Role.MANAGER, "E020", B);
        emp(p, "E023", "Deepa Menon", "HR", Role.MANAGER, "E020", H);
        String[][] staff = {
                {"E101", "Arjun Reddy", "Engineering", "E021", A}, {"E102", "Meera Joshi", "Engineering", "E021", A},
                {"E103", "Vikram Singh", "Engineering", "E021", A}, {"E104", "Ananya Das", "Engineering", "E021", A},
                {"E105", "Karthik N", "Sales", "E022", B}, {"E106", "Pooja Verma", "Sales", "E022", B},
                {"E107", "Imran Khan", "Sales", "E022", B}, {"E108", "Lakshmi P", "HR", "E023", H},
                {"E109", "Suresh B", "HR", "E023", H}, {"E110", "Nisha Gupta", "Engineering", "E021", A}};
        for (String[] s : staff) emp(p, s[0], s[1], s[2], Role.EMPLOYEE, s[3], s[4]);

        // ---- rooms ---------------------------------------------------------------------------------
        BookingRules std = BookingRules.standard();
        room(p, sys, "RM-A101", "Cauvery", A, 1, Kind.MEETING_ROOM, 6, std);
        room(p, sys, "RM-A102", "Krishna", A, 1, Kind.MEETING_ROOM, 8, std);
        room(p, sys, "RM-A201", "Godavari", A, 2, Kind.MEETING_ROOM, 12, std);
        room(p, sys, "RM-A202", "Narmada", A, 2, Kind.MEETING_ROOM, 4, std.withBuffer(0).withMaxDuration(120));
        room(p, sys, "RM-A301", "Himalaya", A, 3, Kind.CONFERENCE_HALL, 30, std);
        room(p, sys, "RM-A401", "Boardroom", A, 4, Kind.BOARDROOM, 16, std.withMinRole(Role.MANAGER).withApproval(true));
        room(p, sys, "RM-B101", "Nilgiri", B, 1, Kind.MEETING_ROOM, 10, std);
        room(p, sys, "RM-B102", "Sahyadri", B, 1, Kind.TRAINING_ROOM, 20, std);
        room(p, sys, "RM-H101", "Charminar", H, 1, Kind.MEETING_ROOM, 8, std);
        room(p, sys, "RM-H102", "Golconda", H, 1, Kind.MEETING_ROOM, 14, std);

        // ---- equipment: installed (fixed) ---------------------------------------------------------
        eq(p, sys, "EQ-DSP-A101", "Smart display Cauvery", Type.SMART_DISPLAY, A, "RM-A101");
        eq(p, sys, "EQ-VC-A102", "VC unit Krishna", Type.VIDEO_CONFERENCING, A, "RM-A102");
        eq(p, sys, "EQ-PRJ-A201", "Projector Godavari", Type.PROJECTOR, A, "RM-A201");
        eq(p, sys, "EQ-VC-A201", "VC unit Godavari", Type.VIDEO_CONFERENCING, A, "RM-A201");
        eq(p, sys, "EQ-VC-A301", "VC unit Himalaya", Type.VIDEO_CONFERENCING, A, "RM-A301");
        eq(p, sys, "EQ-VC-A401", "VC unit Boardroom", Type.VIDEO_CONFERENCING, A, "RM-A401");
        eq(p, sys, "EQ-VC-B101", "VC unit Nilgiri", Type.VIDEO_CONFERENCING, B, "RM-B101");
        eq(p, sys, "EQ-PRJ-B102", "Projector Sahyadri", Type.PROJECTOR, B, "RM-B102");
        eq(p, sys, "EQ-VC-H101", "VC unit Charminar", Type.VIDEO_CONFERENCING, H, "RM-H101");
        // ---- equipment: portable --------------------------------------------------------------------
        eq(p, sys, "EQ-PRJ-P1", "Portable projector 1", Type.PROJECTOR, A, null);
        eq(p, sys, "EQ-PRJ-P2", "Portable projector 2", Type.PROJECTOR, A, null);
        eq(p, sys, "EQ-PRJ-P3", "Portable projector 3", Type.PROJECTOR, B, null);
        eq(p, sys, "EQ-MIC-1", "Wireless microphone 1", Type.MICROPHONE, A, null);
        eq(p, sys, "EQ-MIC-2", "Wireless microphone 2", Type.MICROPHONE, A, null);
        eq(p, sys, "EQ-MIC-3", "Wireless microphone 3", Type.MICROPHONE, H, null);
        eq(p, sys, "EQ-SPK-1", "Speakerphone 1", Type.SPEAKERPHONE, B, null);
        eq(p, sys, "EQ-SPK-2", "Speakerphone 2", Type.SPEAKERPHONE, H, null);
    }

    private static void emp(Platform p, String id, String name, String dept, Role role, String mgr, String office) {
        p.admin.addEmployee(new Employee(id, name, name.toLowerCase().replace(' ', '.') + "@acme.example", dept, role, mgr, office), "SYSTEM");
    }

    private static void room(Platform p, String actor, String id, String name, String office, int floor, Kind kind, int cap, BookingRules rules) {
        p.admin.addFacility(new Facility(id, name, office, floor, kind, cap, rules), actor);
    }

    private static void eq(Platform p, String actor, String id, String name, Type type, String office, String home) {
        p.admin.addEquipment(new Equipment(id, name, type, office, home), actor);
    }

    /**
     * Simulates {@code from..to} of historical usage by moving the clock back and making requests exactly as users
     * would have: two days ahead, some cancelled (free or late), approvals decided by the right people.
     * Room popularity is deliberately uneven so the analytics have something to find.
     */
    public static void simulateHistory(Platform p, MutableClock clock, LocalDate from, LocalDate to, long seed) {
        simulate(p, clock, from, to, seed, 55, 30);
    }

    /** Same as {@link #simulateHistory} with a chosen busyness: each day gets {@code base + [0, spread)} request attempts. */
    public static void simulate(Platform p, MutableClock clock, LocalDate from, LocalDate to, long seed, int base, int spread) {
        Random rnd = new Random(seed);
        String[] rooms = {"RM-A101", "RM-A102", "RM-A201", "RM-A202", "RM-A301", "RM-A401", "RM-B101", "RM-B102", "RM-H101", "RM-H102"};
        int[] weight = {12, 9, 22, 20, 3, 6, 8, 3, 2, 2};
        int weightSum = 0;
        for (int w : weight) weightSum += w;
        List<Employee> staff = new ArrayList<>();
        List<Employee> managers = new ArrayList<>();
        for (Employee e : p.store.employees()) {
            if (e.role() == Role.EMPLOYEE) staff.add(e);
            if (e.role() == Role.MANAGER) managers.add(e);
        }
        staff.sort((x, y) -> x.id().compareTo(y.id()));
        managers.sort((x, y) -> x.id().compareTo(y.id()));
        int[] startHours = {8, 9, 9, 10, 10, 10, 11, 11, 13, 14, 14, 15, 16, 17};
        int[] lengths = {30, 60, 60, 60, 90, 120};

        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY) continue;
            clock.set(d.minusDays(2).atTime(9, 0));
            int attempts = base + rnd.nextInt(spread);
            List<Booking> madeToday = new ArrayList<>();
            for (int i = 0; i < attempts; i++) {
                int pick = rnd.nextInt(weightSum);
                int ri = 0;
                while (pick >= weight[ri]) { pick -= weight[ri]; ri++; }
                Facility room = p.store.facility(rooms[ri]);
                boolean board = room.rules().minRole() == Role.MANAGER;
                Employee who = board ? managers.get(rnd.nextInt(managers.size())) : staff.get(rnd.nextInt(staff.size()));
                int attendees = Math.max(2, Math.min(room.capacity(), 2 + rnd.nextInt(Math.max(1, room.capacity() - 1))));
                if (room.capacity() >= 20) attendees = Math.max(attendees, 12);
                LocalTime start = LocalTime.of(startHours[rnd.nextInt(startHours.length)], rnd.nextBoolean() ? 0 : 30);
                int len = lengths[rnd.nextInt(lengths.length)];
                if (room.rules().maxDurationMinutes() < len) len = room.rules().maxDurationMinutes();
                if (start.plusMinutes(len).isAfter(LocalTime.of(20, 0))) continue;
                List<String> extra = new ArrayList<>();
                if (rnd.nextInt(5) == 0) {
                    String proj = room.office().equals(A) ? "EQ-PRJ-P" + (1 + rnd.nextInt(2)) : room.office().equals(B) ? "EQ-PRJ-P3" : null;
                    if (proj != null && p.store.equipmentIn(room.id()).stream().noneMatch(e -> e.type() == Type.PROJECTOR)) extra.add(proj);
                }
                Result r = p.bookings.request(new BookingRequest(who.id(), "Meeting", room.id(), extra,
                        new TimeSlot(d.atTime(start), d.atTime(start).plusMinutes(len)), attendees));
                if (!r.success()) continue;
                madeToday.add(r.booking());
                for (ApprovalRequest ar : r.approvals()) {
                    boolean ok = rnd.nextInt(100) < 88;
                    String approver = ar.assignedApproverId() != null ? ar.assignedApproverId() : "E010";
                    p.approvals.decide(ar.id(), approver, ok, ok ? "OK" : "Not available for this purpose");
                }
            }
            // some bookings get cancelled: 60% well in advance, 40% on the morning of the meeting (late)
            for (Booking b : madeToday) {
                if (!b.status().holdsResources() || rnd.nextInt(100) >= 13) continue;
                if (rnd.nextInt(100) < 60) clock.set(d.minusDays(1).atTime(9, 0));
                else clock.set(d.atTime(7, 30));
                p.bookings.cancel(b.id(), b.requesterId(), "Plans changed");
            }
        }
    }

    /** Convenience for demos and tests. */
    public static String describe(List<Conflict> conflicts) {
        StringBuilder sb = new StringBuilder();
        for (Conflict c : conflicts) sb.append("     x ").append(c).append('\n');
        return sb.toString();
    }

    public static Duration minutes(long m) { return Duration.ofMinutes(m); }

    public static LocalDateTime at(int y, int mo, int d, int h, int mi) { return LocalDateTime.of(y, mo, d, h, mi); }
}

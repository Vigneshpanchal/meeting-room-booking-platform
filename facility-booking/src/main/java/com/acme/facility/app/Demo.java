package com.acme.facility.app;

import com.acme.facility.Platform;
import com.acme.facility.engine.AvailabilityService;
import com.acme.facility.engine.AvailabilityService.Alternative;
import com.acme.facility.model.ApprovalRequest;
import com.acme.facility.model.AuditEntry;
import com.acme.facility.model.Block;
import com.acme.facility.model.Booking;
import com.acme.facility.model.Equipment;
import com.acme.facility.model.RecurrenceRule;
import com.acme.facility.model.TimeSlot;
import com.acme.facility.service.AnalyticsService;
import com.acme.facility.service.BookingService.BookingRequest;
import com.acme.facility.service.BookingService.ConflictMode;
import com.acme.facility.service.BookingService.Result;
import com.acme.facility.service.FacilityAdminService.BlockResult;
import com.acme.facility.service.PlatformException;
import com.acme.facility.service.RecurringBookingService.OccurrencePreview;
import com.acme.facility.service.RecurringBookingService.SeriesPreview;
import com.acme.facility.service.RecurringBookingService.SeriesRequest;
import com.acme.facility.service.RecurringBookingService.SeriesResult;
import com.acme.facility.util.MutableClock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * End-to-end walk-through of every functional module. Run with an optional output directory for the CSV report:
 * {@code java -cp out/main com.acme.facility.app.Demo [outDir]}
 */
public final class Demo {

    private static MutableClock clock;
    private static Platform p;

    public static void main(String[] args) throws Exception {
        clock = new MutableClock(LocalDateTime.of(2026, 9, 29, 9, 0), ZoneId.of("Asia/Kolkata"));
        p = Platform.withDefaults(clock);

        title("0. SETUP - organisation and simulated history");
        SeedData.loadOrganisation(p);
        System.out.printf("Loaded %d employees, %d rooms, %d equipment items.%n",
                p.store.employees().size(), p.store.facilities().size(), p.store.equipment().size());
        SeedData.simulateHistory(p, clock, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 11, 25), 42L);
        clock.set(LocalDateTime.of(2026, 11, 26, 15, 10));
        var hk = p.bookings.housekeeping();
        System.out.printf("Simulated Oct-Nov 2026 history: %d bookings stored, %d marked COMPLETED by housekeeping, %d audit entries.%n",
                p.store.bookings().size(), hk.completed(), p.audit.size());
        System.out.println("Simulation clock now: " + LocalDateTime.now(clock));

        // ---------------------------------------------------------------------------------------------
        title("1. BOOKING REQUEST - validated and confirmed");
        Result r1 = book("E101", "RM-A201", List.of(), slot(2026, 12, 1, 10, 0, 11, 0), 8, "Sprint planning");
        show("E101 -> Godavari Tue 10:00-11:00", r1);

        title("2. CONFLICT DETECTION - overlap, with alternatives");
        Result r2 = book("E102", "RM-A201", List.of(), slot(2026, 12, 1, 10, 30, 11, 30), 6, "Design review");
        show("E102 -> Godavari Tue 10:30-11:30 (overlaps)", r2);

        title("3. TURNAROUND BUFFER - 10 minute gap between bookings in the same room");
        Result r3a = book("E103", "RM-A201", List.of(), slot(2026, 12, 1, 11, 0, 12, 0), 5, "1:1");
        show("E103 -> Godavari 11:00-12:00 (starts right after E101)", r3a);
        Result r3b = book("E103", "RM-A201", List.of(), slot(2026, 12, 1, 11, 10, 12, 0), 5, "1:1");
        show("E103 -> Godavari 11:10-12:00", r3b);
        Booking e103 = r3b.booking();

        title("4. EQUIPMENT - portable item reserved separately, fixed item bound to its room");
        Result r4a = book("E101", "RM-A102", List.of("EQ-PRJ-P1"), slot(2026, 12, 1, 14, 0, 15, 0), 6, "Client demo");
        show("E101 -> Krishna + portable projector P1, 14:00-15:00", r4a);
        Result r4b = book("E104", "RM-A202", List.of("EQ-PRJ-P1"), slot(2026, 12, 1, 14, 30, 15, 30), 3, "Training");
        show("E104 -> Narmada + projector P1 14:30-15:30 (projector already out)", r4b);
        Result r4c = book("E104", "RM-A202", List.of("EQ-PRJ-A201"), slot(2026, 12, 2, 10, 0, 11, 0), 3, "Training");
        show("E104 -> Narmada + projector installed in Godavari", r4c);
        Result r4d = book("E104", null, List.of("EQ-MIC-1"), slot(2026, 12, 2, 10, 0, 11, 0), 1, "Mic for town hall");
        show("E104 -> microphone only (equipment-only booking)", r4d);

        title("5. AVAILABILITY - find a room by capacity, equipment and office");
        var opts = p.availability.findRooms(new AvailabilityService.Query("E101", SeedData.A, slot(2026, 12, 2, 14, 0, 15, 0), 10,
                Set.of(Equipment.Type.VIDEO_CONFERENCING, Equipment.Type.PROJECTOR)));
        System.out.println("Rooms in Tower A for 10 people with VC + projector, Wed 02-Dec 14:00-15:00 (best fit first):");
        opts.forEach(o -> System.out.printf("   %-10s cap %2d  spare seats %2d  add portable: %s%n", o.room().name(), o.room().capacity(), o.spareSeats(), o.portableEquipmentIds()));
        System.out.println("Free windows (>= 60 min) in Godavari on Tue 01-Dec:");
        p.availability.freeSlots("RM-A201", LocalDate.of(2026, 12, 1), 60).forEach(s -> System.out.println("   " + s));

        title("6. APPROVAL - special facility (boardroom), permissions, no self-approval");
        Result r6a = book("E101", "RM-A401", List.of(), slot(2026, 12, 2, 14, 0, 16, 0), 8, "Team lunch-and-learn");
        show("E101 (employee) -> Boardroom", r6a);
        Result r6b = book("E021", "RM-A401", List.of(), slot(2026, 12, 2, 14, 0, 16, 0), 10, "Quarterly review");
        show("E021 (manager) -> Boardroom 14:00-16:00", r6b);
        ApprovalRequest ap6 = r6b.approvals().get(0);
        attempt("E021 tries to approve own request", () -> p.approvals.decide(ap6.id(), "E021", true, "me"));
        attempt("E020 (manager, wrong role) tries to approve", () -> p.approvals.decide(ap6.id(), "E020", true, "ok"));
        tick();
        p.approvals.decide(ap6.id(), "E010", true, "Approved for quarterly review");
        System.out.println("   E010 (facility team) approved -> booking is now " + r6b.booking().status());

        title("7. APPROVAL - high-capacity hall: pending requests hold the slot, rejection releases it");
        Result r7a = book("E101", "RM-A301", List.of(), slot(2026, 12, 3, 9, 0, 12, 0), 25, "Product workshop");
        show("E101 -> Himalaya (30 seats) Thu 09:00-12:00", r7a);
        Result r7b = book("E102", "RM-A301", List.of(), slot(2026, 12, 3, 9, 0, 12, 0), 25, "Workshop");
        show("E102 -> same hall/slot while E101 is pending", r7b);
        tick();
        p.approvals.decide(r7a.approvals().get(0).id(), "E011", false, "Hall reserved for an all-hands rehearsal");
        System.out.println("   E011 rejected E101's request -> booking is " + r7a.booking().status() + ", slot released");
        Result r7c = book("E102", "RM-A301", List.of(), slot(2026, 12, 3, 9, 0, 12, 0), 25, "Workshop");
        show("E102 retries the same slot", r7c);

        title("8. RESCHEDULE - conflicts are re-checked; stretching a booking re-triggers approval");
        Result r8a = p.bookings.reschedule(e103.id(), slot(2026, 12, 1, 10, 30, 11, 30), "E103");
        show("E103 moves to 10:30-11:30 (clashes with E101)", r8a);
        Result r8b = p.bookings.reschedule(e103.id(), slot(2026, 12, 1, 13, 0, 17, 0), "E103");
        show("E103 moves to 13:00-17:00 (4 hours)", r8b);
        ApprovalRequest ap8 = r8b.approvals().get(0);
        System.out.println("   Manager E021 now decides: " + ap8);
        p.approvals.decide(ap8.id(), "E021", true, "Workshop approved");
        System.out.println("   -> booking is " + e103.status());

        title("9. MAINTENANCE WINDOW - blocks bookings and cancels the ones already there");
        Result r9 = book("E103", "RM-A102", List.of(), slot(2026, 12, 4, 9, 0, 10, 0), 4, "Planning");
        show("E103 books Krishna Fri 09:00-10:00", r9);
        attempt("E104 (employee) tries to add a maintenance window", () ->
                p.admin.addBlock("RM-A102", slot(2026, 12, 4, 8, 0, 20, 0), Block.Type.MAINTENANCE, "HVAC", "E104", false));
        tick();
        BlockResult br = p.admin.addBlock("RM-A102", slot(2026, 12, 4, 8, 0, 20, 0), Block.Type.MAINTENANCE,
                "HVAC servicing", "E010", true);
        System.out.println("   E010 blocked Krishna all day Fri 04-Dec; affected bookings: " + br.affected().size()
                + ", cancelled: " + br.cancelled().size() + " (" + br.cancelled().get(0).id() + " -> " + br.cancelled().get(0).status() + ")");
        Result r9b = book("E104", "RM-A102", List.of(), slot(2026, 12, 4, 10, 0, 11, 0), 4, "Sync");
        show("E104 -> Krishna Fri 10:00-11:00", r9b);

        title("10. RECURRING BOOKING - preview, conflicts, all-or-nothing vs skip");
        book("E102", "RM-A202", List.of(), slot(2026, 12, 21, 9, 30, 10, 0), 3, "Ad-hoc call");
        BookingRequest standup = new BookingRequest("E021", "Engineering standup", "RM-A202", List.of(),
                slot(2026, 12, 7, 9, 30, 10, 0), 4);
        RecurrenceRule weekly = RecurrenceRule.weekly(1, Set.of(DayOfWeek.MONDAY), 8);
        SeriesPreview prev = p.recurring.preview(new SeriesRequest(standup, weekly, ConflictMode.ALL_OR_NOTHING));
        System.out.println("   Preview of 8 weekly Monday stand-ups in Narmada (" + prev.conflictCount() + " conflict):");
        for (OccurrencePreview o : prev.occurrences()) {
            System.out.printf("     #%d %s  %s%n", o.index(), o.slot(), o.available() ? "free" : "CONFLICT " + o.conflicts().get(0).type());
            o.alternatives().forEach(a -> System.out.println("          suggestion: " + a));
        }
        SeriesResult sr1 = p.recurring.create(new SeriesRequest(standup, weekly, ConflictMode.ALL_OR_NOTHING));
        System.out.println("   ALL_OR_NOTHING -> booked " + sr1.created().size() + ", skipped " + sr1.skipped().size());
        SeriesResult sr2 = p.recurring.create(new SeriesRequest(standup, weekly, ConflictMode.SKIP_CONFLICTS));
        System.out.println("   SKIP_CONFLICTS -> booked " + sr2.created().size() + ", skipped " + sr2.skipped().size()
                + " (skipped: " + sr2.skipped().stream().map(x -> x.request().slot().date().toString()).toList() + ")  series " + sr2.seriesId());
        SeriesResult sr3 = p.recurring.create(new SeriesRequest(
                new BookingRequest("E101", "Daily", "RM-A101", List.of(), slot(2027, 1, 4, 9, 0, 9, 30), 3),
                RecurrenceRule.daily(1, 20), ConflictMode.ALL_OR_NOTHING));
        System.out.println("   E101 (employee) asks for a 20-occurrence series -> " + sr3.errors());
        tick();
        var cancelledSeries = p.recurring.cancelSeries(sr2.seriesId(), "E021", "Standup moved to Slack");
        System.out.println("   E021 cancels the series -> " + cancelledSeries.size() + " future occurrences released");

        title("11. CANCELLATION - released slot is immediately bookable");
        Booking victim = r1.booking();
        Booking cancelled = p.bookings.cancel(victim.id(), "E101", "Sprint moved");
        System.out.println("   E101 cancels " + cancelled.id() + " (" + cancelled.slot() + ") -> " + cancelled.status()
                + (cancelled.lateCancellation() ? " (late)" : " (free cancellation)"));
        Result r11 = book("E102", "RM-A201", List.of(), slot(2026, 12, 1, 10, 30, 11, 30), 6, "Design review");
        show("E102 retries Godavari 10:30-11:30 right after the release", r11);
        attempt("E104 tries to cancel E102's booking", () -> p.bookings.cancel(r11.booking().id(), "E104", "nope"));

        title("12. CONCURRENCY - 40 simultaneous requests for one room + one speakerphone");
        concurrencyDemo();

        title("13. TIME-BASED RULES - late cancellation, no cancelling after start, completion");
        Result r13a = book("E108", "RM-H102", List.of(), slot(2026, 11, 27, 10, 0, 11, 0), 6, "HR sync");
        Result r13b = book("E109", "RM-H101", List.of(), slot(2026, 11, 27, 12, 0, 13, 0), 4, "Interview");
        Result r13c = book("E108", "RM-H102", List.of(), slot(2026, 11, 27, 15, 0, 16, 0), 6, "Offer discussion");
        clock.set(LocalDateTime.of(2026, 11, 27, 8, 30));
        Booking late = p.bookings.cancel(r13a.booking().id(), "E108", "Candidate rescheduled");
        System.out.println("   [27-Nov 08:30] E108 cancels the 10:00 booking (1.5 h before) -> " + late.status() + ", lateCancellation=" + late.lateCancellation());
        clock.set(LocalDateTime.of(2026, 11, 27, 12, 30));
        attempt("[27-Nov 12:30] E109 tries to cancel the meeting that started 12:00", () -> p.bookings.cancel(r13b.booking().id(), "E109", "no-show"));
        clock.set(LocalDateTime.of(2026, 11, 27, 18, 0));
        var hk2 = p.bookings.housekeeping();
        System.out.println("   [27-Nov 18:00] housekeeping completed " + hk2.completed() + " bookings; E109's is now " + r13b.booking().status()
                + ", E108's afternoon one " + r13c.booking().status());

        title("14. AUDIT HISTORY - Everything that happened to one booking");
        for (AuditEntry e : p.audit.history(e103.id())) System.out.println("   " + fmt(e));
        System.out.println("   ... and approval " + ap8.id() + ":");
        for (AuditEntry e : p.audit.history(ap8.id())) System.out.println("   " + fmt(e));
        System.out.println("   Total audit entries: " + p.audit.size());

        title("15. FACILITY ANALYTICS - 01-Oct-2026 to 27-Nov-2026");
        AnalyticsService.Report rep = p.analytics.generate(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 11, 27), 20.0);
        String text = AnalyticsService.toText(rep);
        System.out.println(text);
        if (args.length > 0) {
            Path dir = Path.of(args[0]);
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("utilization-report.txt"), text);
            Files.writeString(dir.resolve("utilization-report.csv"), AnalyticsService.toCsv(rep));
            System.out.println("Report written to " + dir.toAbsolutePath());
        }
    }

    // ---- concurrency demo ------------------------------------------------------------------------------
    private static void concurrencyDemo() throws Exception {
        int threads = 40;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger denied = new AtomicInteger();
        String[] who = {"E101", "E102", "E103", "E104", "E105", "E106", "E107", "E108", "E109", "E110"};
        TimeSlot s = slot(2026, 12, 2, 9, 0, 10, 0);
        List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final int n = i;
            futures.add(pool.submit(() -> {
                ready.countDown();
                try { go.await(); } catch (InterruptedException e) { return; }
                // half the threads want room+speakerphone, half the speakerphone alone: overlapping resource sets
                BookingRequest req = n % 2 == 0
                        ? new BookingRequest(who[n % who.length], "Race", "RM-B101", List.of("EQ-SPK-1"), s, 4)
                        : new BookingRequest(who[n % who.length], "Race", null, List.of("EQ-SPK-1"), s, 1);
                if (p.bookings.request(req).success()) ok.incrementAndGet(); else denied.incrementAndGet();
            }));
        }
        ready.await();
        go.countDown();
        for (var f : futures) f.get();
        pool.shutdown();
        System.out.printf("   %d threads raced for speakerphone EQ-SPK-1 at the same time: %d succeeded, %d denied.%n", threads, ok.get(), denied.get());
        System.out.println("   Active reservations on EQ-SPK-1 on 02-Dec: " + p.index.active("EQ-SPK-1").size());
    }

    // ---- helpers -----------------------------------------------------------------------------------------
    private static Result book(String who, String room, List<String> equipment, TimeSlot s, int attendees, String purpose) {
        tick();
        return p.bookings.request(new BookingRequest(who, purpose, room, equipment, s, attendees));
    }

    private static void tick() { clock.advance(Duration.ofMinutes(3)); }

    private static void show(String label, Result r) {
        System.out.println(" > " + label);
        if (r.success()) {
            System.out.println("     OK  " + r.booking());
            r.approvals().forEach(a -> System.out.println("     approval needed: " + a));
        } else {
            System.out.print(SeedData.describe(r.conflicts()));
            for (Alternative a : r.alternatives()) System.out.println("     -> " + a);
        }
    }

    private static void attempt(String label, Runnable action) {
        try {
            action.run();
            System.out.println(" > " + label + "\n     (unexpectedly allowed)");
        } catch (PlatformException e) {
            System.out.println(" > " + label + "\n     DENIED: " + e.getMessage());
        }
    }

    private static TimeSlot slot(int y, int mo, int d, int h1, int m1, int h2, int m2) {
        return new TimeSlot(LocalDateTime.of(y, mo, d, h1, m1), LocalDateTime.of(y, mo, d, h2, m2));
    }

    private static String fmt(AuditEntry e) {
        return String.format("#%-4d %s  %-6s %-20s %s", e.seq(),
                java.time.LocalDateTime.ofInstant(e.at(), ZoneId.of("Asia/Kolkata")).toString().replace('T', ' '),
                e.actorId(), e.action(), e.details());
    }

    private static void title(String t) {
        System.out.println("\n==== " + t + " " + "=".repeat(Math.max(3, 96 - t.length())));
    }
}

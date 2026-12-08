package com.acme.facility.service;

import com.acme.facility.model.Block;
import com.acme.facility.model.Booking;
import com.acme.facility.model.BookingRules;
import com.acme.facility.model.Equipment;
import com.acme.facility.model.Facility;
import com.acme.facility.model.ResourceStatus;
import com.acme.facility.model.TimeSlot;
import com.acme.facility.store.DataStore;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Facility analytics for management: utilisation, booking frequency, cancellation rates, peak demand and
 * capacity-planning hints. Utilisation = booked minutes / bookable minutes, where bookable minutes are the
 * operating hours of the open days in the period minus maintenance and blocked windows.
 */
public final class AnalyticsService {

    public record ResourceStats(String id, String name, String office, boolean room, int capacity,
                                int bookings, long bookedMinutes, long availableMinutes, double utilizationPct,
                                double avgDurationMin, int cancellations, int lateCancellations,
                                double cancellationRatePct, double avgFillPct) {}

    public record PeakCell(DayOfWeek day, int hour, double occupancyPct) {}

    public record Report(LocalDate from, LocalDate to,
                         List<ResourceStats> rooms, List<ResourceStats> equipment,
                         double[][] heat, List<PeakCell> peaks,
                         List<ResourceStats> mostUsed, List<ResourceStats> underused,
                         int totalBookings, int totalCancellations, int totalLateCancellations,
                         double overallUtilizationPct, double overallCancellationRatePct,
                         List<String> planningNotes) {}

    private static final int FIRST_HOUR = 8;
    private static final int LAST_HOUR = 19;

    private final DataStore store;

    public AnalyticsService(DataStore store) {
        this.store = store;
    }

    public Report generate(LocalDate from, LocalDate to, double underusedThresholdPct) {
        Map<String, Acc> acc = new HashMap<>();
        double[][] heatMinutes = new double[7][24];

        for (Booking b : store.bookings()) {
            LocalDate d = b.slot().date();
            if (d.isBefore(from) || d.isAfter(to)) continue;
            for (String rid : b.resourceIds()) {
                Acc a = acc.computeIfAbsent(rid, k -> new Acc());
                if (b.status().fulfilled()) {
                    a.bookings++;
                    a.minutes += b.slot().minutes();
                    Facility f = store.facility(rid);
                    if (f != null) {
                        a.fillSum += Math.min(1.0, (double) b.attendees() / f.capacity());
                        addHeat(heatMinutes, b.slot());
                    }
                } else if (b.status() == Booking.Status.CANCELLED) {
                    a.cancelled++;
                    if (b.lateCancellation()) a.late++;
                }
            }
        }

        List<ResourceStats> rooms = new ArrayList<>();
        int roomCount = 0;
        for (Facility f : store.facilities()) {
            if (f.status() == ResourceStatus.RETIRED) continue;
            roomCount++;
            rooms.add(stats(f.id(), f.name(), f.office(), true, f.capacity(), f.rules(), acc.get(f.id()), from, to));
        }
        List<ResourceStats> equipment = new ArrayList<>();
        for (Equipment e : store.equipment()) {
            if (e.status() == ResourceStatus.RETIRED) continue;
            equipment.add(stats(e.id(), e.name(), e.office(), false, 0, BookingRules.standard(), acc.get(e.id()), from, to));
        }
        rooms.sort(Comparator.comparingDouble(ResourceStats::utilizationPct).reversed());
        equipment.sort(Comparator.comparingDouble(ResourceStats::utilizationPct).reversed());

        // ---- peak demand: share of all rooms occupied in each weekday/hour slot ------------------------
        int[] dayCount = new int[7];
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) dayCount[d.getDayOfWeek().getValue() - 1]++;
        double[][] heat = new double[7][24];
        List<PeakCell> cells = new ArrayList<>();
        for (int dow = 0; dow < 7; dow++) {
            for (int h = FIRST_HOUR; h <= LAST_HOUR; h++) {
                double denom = (double) roomCount * dayCount[dow] * 60;
                heat[dow][h] = denom == 0 ? 0 : 100.0 * heatMinutes[dow][h] / denom;
                if (heat[dow][h] > 0) cells.add(new PeakCell(DayOfWeek.of(dow + 1), h, heat[dow][h]));
            }
        }
        cells.sort(Comparator.comparingDouble(PeakCell::occupancyPct).reversed());
        List<PeakCell> peaks = cells.subList(0, Math.min(5, cells.size()));

        // ---- rankings -----------------------------------------------------------------------------------
        List<ResourceStats> activeRooms = rooms.stream()
                .filter(r -> store.facility(r.id()).status() == ResourceStatus.ACTIVE).toList();
        List<ResourceStats> mostUsed = activeRooms.stream()
                .sorted(Comparator.comparingInt(ResourceStats::bookings).reversed()).limit(3).toList();
        List<ResourceStats> underused = activeRooms.stream()
                .filter(r -> r.utilizationPct() < underusedThresholdPct)
                .sorted(Comparator.comparingDouble(ResourceStats::utilizationPct)).toList();

        int totalBookings = rooms.stream().mapToInt(ResourceStats::bookings).sum();
        int totalCancelled = rooms.stream().mapToInt(ResourceStats::cancellations).sum();
        int totalLate = rooms.stream().mapToInt(ResourceStats::lateCancellations).sum();
        long booked = rooms.stream().mapToLong(ResourceStats::bookedMinutes).sum();
        long available = rooms.stream().mapToLong(ResourceStats::availableMinutes).sum();
        double overallUtil = available == 0 ? 0 : 100.0 * booked / available;
        double overallCancel = totalBookings + totalCancelled == 0 ? 0 : 100.0 * totalCancelled / (totalBookings + totalCancelled);

        List<String> notes = planningNotes(rooms, underusedThresholdPct, peaks);
        return new Report(from, to, rooms, equipment, heat, peaks, mostUsed, underused, totalBookings, totalCancelled,
                totalLate, overallUtil, overallCancel, notes);
    }

    // ---- rendering ---------------------------------------------------------------------------------------
    public static String toText(Report r) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ENGLISH, "FACILITY UTILISATION REPORT  %s to %s%n%n", r.from(), r.to()));
        sb.append(String.format(Locale.ENGLISH,
                "Overall room utilisation : %.1f%%%nFulfilled room bookings  : %d%nCancellations           : %d (%.1f%% of requests that reached a room; %d late)%n%n",
                r.overallUtilizationPct(), r.totalBookings(), r.totalCancellations(), r.overallCancellationRatePct(),
                r.totalLateCancellations()));

        sb.append("ROOMS (sorted by utilisation)\n");
        sb.append(String.format("%-8s %-11s %-18s %4s %6s %8s %7s %6s %5s %6s%n",
                "ID", "Room", "Office", "Cap", "Books", "Hours", "Util%", "Avg-m", "Canc", "Fill%"));
        for (ResourceStats s : r.rooms()) {
            sb.append(String.format(Locale.ENGLISH, "%-8s %-11s %-18s %4d %6d %8.1f %6.1f%% %6.0f %5d %5.0f%%%n",
                    s.id(), trim(s.name(), 11), trim(s.office(), 18), s.capacity(), s.bookings(), s.bookedMinutes() / 60.0,
                    s.utilizationPct(), s.avgDurationMin(), s.cancellations(), s.avgFillPct()));
        }

        sb.append("\nEQUIPMENT (sorted by utilisation)\n");
        sb.append(String.format("%-12s %-26s %6s %8s %7s %5s%n", "ID", "Item", "Books", "Hours", "Util%", "Canc"));
        for (ResourceStats s : r.equipment()) {
            if (s.bookings() == 0 && s.cancellations() == 0) continue;
            sb.append(String.format(Locale.ENGLISH, "%-12s %-26s %6d %8.1f %6.1f%% %5d%n",
                    s.id(), trim(s.name(), 26), s.bookings(), s.bookedMinutes() / 60.0, s.utilizationPct(), s.cancellations()));
        }

        sb.append("\nPEAK DEMAND - % of all rooms occupied, by weekday and hour\n");
        sb.append(String.format("%-5s", ""));
        for (int h = FIRST_HOUR; h <= LAST_HOUR; h++) sb.append(String.format("%5d", h));
        sb.append('\n');
        for (int dow = 0; dow < 5; dow++) {
            sb.append(String.format("%-5s", DayOfWeek.of(dow + 1).toString().substring(0, 3)));
            for (int h = FIRST_HOUR; h <= LAST_HOUR; h++) sb.append(String.format(Locale.ENGLISH, "%5.0f", r.heat()[dow][h]));
            sb.append('\n');
        }
        sb.append("Top peak slots: ");
        for (PeakCell c : r.peaks()) {
            sb.append(String.format(Locale.ENGLISH, "%s %02d:00 (%.0f%%)  ", c.day().toString().substring(0, 3), c.hour(), c.occupancyPct()));
        }
        sb.append("\n\nMOST FREQUENTLY USED: ");
        r.mostUsed().forEach(s -> sb.append(s.name()).append(" (").append(s.bookings()).append(")  "));
        sb.append("\nUNDERUTILISED       : ");
        if (r.underused().isEmpty()) sb.append("none");
        r.underused().forEach(s -> sb.append(String.format(Locale.ENGLISH, "%s (%.1f%%)  ", s.name(), s.utilizationPct())));
        sb.append("\n\nCAPACITY PLANNING NOTES\n");
        for (String n : r.planningNotes()) sb.append(" - ").append(n).append('\n');
        return sb.toString();
    }

    public static String toCsv(Report r) {
        StringBuilder sb = new StringBuilder("type,id,name,office,capacity,bookings,booked_hours,available_hours,utilisation_pct,avg_duration_min,cancellations,late_cancellations,cancellation_rate_pct,avg_fill_pct\n");
        for (ResourceStats s : r.rooms()) csvRow(sb, "room", s);
        for (ResourceStats s : r.equipment()) csvRow(sb, "equipment", s);
        return sb.toString();
    }

    private static void csvRow(StringBuilder sb, String type, ResourceStats s) {
        sb.append(String.format(Locale.ENGLISH, "%s,%s,\"%s\",\"%s\",%d,%d,%.2f,%.2f,%.2f,%.1f,%d,%d,%.2f,%.1f%n",
                type, s.id(), s.name(), s.office(), s.capacity(), s.bookings(), s.bookedMinutes() / 60.0,
                s.availableMinutes() / 60.0, s.utilizationPct(), s.avgDurationMin(), s.cancellations(),
                s.lateCancellations(), s.cancellationRatePct(), s.avgFillPct()));
    }

    // ---- internals ---------------------------------------------------------------------------------------
    private static final class Acc {
        int bookings;
        long minutes;
        int cancelled;
        int late;
        double fillSum;
    }

    private ResourceStats stats(String id, String name, String office, boolean room, int capacity, BookingRules rules,
                                Acc a, LocalDate from, LocalDate to) {
        if (a == null) a = new Acc();
        long available = availableMinutes(id, rules, from, to);
        double util = available == 0 ? 0 : 100.0 * a.minutes / available;
        double avgDur = a.bookings == 0 ? 0 : (double) a.minutes / a.bookings;
        int reached = a.bookings + a.cancelled;
        double cancelRate = reached == 0 ? 0 : 100.0 * a.cancelled / reached;
        double fill = room && a.bookings > 0 ? 100.0 * a.fillSum / a.bookings : 0;
        return new ResourceStats(id, name, office, room, capacity, a.bookings, a.minutes, available, util, avgDur,
                a.cancelled, a.late, cancelRate, fill);
    }

    private long availableMinutes(String resourceId, BookingRules rules, LocalDate from, LocalDate to) {
        long total = 0;
        List<Block> blocks = store.blocksFor(resourceId);
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (!rules.isOpenOn(d.getDayOfWeek())) continue;
            TimeSlot hours = TimeSlot.of(d, rules.opens(), rules.closes());
            total += rules.dailyMinutes() - blockedMinutes(blocks, hours);
        }
        return Math.max(0, total);
    }

    /** Minutes of {@code hours} covered by the union of blocks (overlapping blocks are not double counted). */
    private static long blockedMinutes(List<Block> blocks, TimeSlot hours) {
        List<TimeSlot> clipped = new ArrayList<>();
        for (Block b : blocks) {
            if (!b.slot().overlaps(hours)) continue;
            LocalDateTime s = b.slot().start().isAfter(hours.start()) ? b.slot().start() : hours.start();
            LocalDateTime e = b.slot().end().isBefore(hours.end()) ? b.slot().end() : hours.end();
            clipped.add(new TimeSlot(s, e));
        }
        clipped.sort(Comparator.naturalOrder());
        long total = 0;
        LocalDateTime cursor = null;
        for (TimeSlot c : clipped) {
            LocalDateTime s = (cursor != null && cursor.isAfter(c.start())) ? cursor : c.start();
            if (c.end().isAfter(s)) total += java.time.Duration.between(s, c.end()).toMinutes();
            if (cursor == null || c.end().isAfter(cursor)) cursor = c.end();
        }
        return total;
    }

    private static void addHeat(double[][] heat, TimeSlot slot) {
        int dow = slot.start().getDayOfWeek().getValue() - 1;
        for (int h = slot.start().getHour(); h <= slot.end().getHour() && h < 24; h++) {
            TimeSlot bucket = TimeSlot.of(slot.date(), java.time.LocalTime.of(h, 0), h == 23 ? java.time.LocalTime.of(23, 59) : java.time.LocalTime.of(h + 1, 0));
            heat[dow][h] += slot.overlapMinutes(bucket);
        }
    }

    private List<String> planningNotes(List<ResourceStats> rooms, double underusedThreshold, List<PeakCell> peaks) {
        List<String> notes = new ArrayList<>();
        for (ResourceStats s : rooms) {
            if (s.bookings() >= 5 && s.capacity() >= 8 && s.avgFillPct() < 40) {
                notes.add(String.format(Locale.ENGLISH, "%s seats %d but meetings fill only %.0f%% of it on average: candidate for splitting into smaller rooms.",
                        s.name(), s.capacity(), s.avgFillPct()));
            }
            if (s.utilizationPct() >= 60) {
                notes.add(String.format(Locale.ENGLISH, "%s runs at %.0f%% utilisation: capacity pressure, consider adding a comparable room in %s.",
                        s.name(), s.utilizationPct(), s.office()));
            }
            if (s.bookings() > 0 && s.utilizationPct() < underusedThreshold) {
                notes.add(String.format(Locale.ENGLISH, "%s is used only %.0f%% of bookable time: review its location, equipment or visibility.",
                        s.name(), s.utilizationPct()));
            }
            if (s.cancellationRatePct() >= 20 && s.cancellations() >= 3) {
                notes.add(String.format(Locale.ENGLISH, "%s has a %.0f%% cancellation rate: consider a stricter cancellation window for this room.",
                        s.name(), s.cancellationRatePct()));
            }
        }
        if (!peaks.isEmpty()) {
            PeakCell p = peaks.get(0);
            notes.add(String.format(Locale.ENGLISH, "Busiest slot is %s %02d:00 with %.0f%% of rooms occupied: encourage off-peak scheduling or stagger meeting starts.",
                    p.day().toString().charAt(0) + p.day().toString().substring(1).toLowerCase(), p.hour(), p.occupancyPct()));
        }
        return notes;
    }

    private static String trim(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n);
    }
}

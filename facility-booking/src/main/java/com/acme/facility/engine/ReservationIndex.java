package com.acme.facility.engine;

import com.acme.facility.model.Booking;
import com.acme.facility.model.TimeSlot;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * Calendar of ACTIVE reservations (pending or confirmed) per resource, ordered by start time.
 *
 * Invariant: the active reservations of one resource never overlap (the conflict engine guarantees this).
 * Because the intervals are disjoint and sorted, an overlap query only has to walk backwards from the last
 * reservation starting before the query window ends and stop at the first one that ends before the window
 * starts, giving O(log n + k) lookups instead of scanning the whole calendar.
 */
public final class ReservationIndex {

    private final Map<String, ConcurrentSkipListMap<LocalDateTime, Booking>> calendars = new ConcurrentHashMap<>();

    public void add(Booking b) {
        for (String rid : b.resourceIds()) {
            ConcurrentSkipListMap<LocalDateTime, Booking> cal =
                    calendars.computeIfAbsent(rid, k -> new ConcurrentSkipListMap<>());
            Booking previous = cal.putIfAbsent(b.slot().start(), b);
            if (previous != null && previous != b) {
                throw new IllegalStateException("Invariant violated: " + rid + " already has a reservation starting "
                        + b.slot().start() + " (" + previous.id() + ")");
            }
        }
    }

    public void remove(Booking b) {
        for (String rid : b.resourceIds()) {
            ConcurrentSkipListMap<LocalDateTime, Booking> cal = calendars.get(rid);
            if (cal != null) cal.remove(b.slot().start(), b);
        }
    }

    /**
     * Active reservations of {@code resourceId} that overlap {@code slot} once both sides are widened by
     * {@code bufferMinutes}. {@code excludeBookingId} lets a booking be re-checked against itself (reschedule).
     */
    public List<Booking> findOverlapping(String resourceId, TimeSlot slot, int bufferMinutes, String excludeBookingId) {
        NavigableMap<LocalDateTime, Booking> cal = calendars.get(resourceId);
        if (cal == null || cal.isEmpty()) return List.of();

        LocalDateTime windowStart = slot.start().minusMinutes(bufferMinutes);
        LocalDateTime windowEnd = slot.end().plusMinutes(bufferMinutes);

        List<Booking> hits = new ArrayList<>();
        Map.Entry<LocalDateTime, Booking> e = cal.lowerEntry(windowEnd);
        while (e != null) {
            Booking b = e.getValue();
            if (!b.slot().end().isAfter(windowStart)) break; // sorted + disjoint: nothing earlier can overlap
            if (excludeBookingId == null || !excludeBookingId.equals(b.id())) hits.add(b);
            e = cal.lowerEntry(e.getKey());
        }
        hits.sort(Comparator.comparing(b -> b.slot().start()));
        return hits;
    }

    /** All active reservations of a resource in start order. */
    public List<Booking> active(String resourceId) {
        ConcurrentSkipListMap<LocalDateTime, Booking> cal = calendars.get(resourceId);
        return cal == null ? List.of() : new ArrayList<>(cal.values());
    }

    public int size(String resourceId) {
        ConcurrentSkipListMap<LocalDateTime, Booking> cal = calendars.get(resourceId);
        return cal == null ? 0 : cal.size();
    }
}

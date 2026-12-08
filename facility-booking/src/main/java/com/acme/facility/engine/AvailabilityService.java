package com.acme.facility.engine;

import com.acme.facility.model.Block;
import com.acme.facility.model.Booking;
import com.acme.facility.model.BookingRules;
import com.acme.facility.model.Equipment;
import com.acme.facility.model.Facility;
import com.acme.facility.model.ResourceStatus;
import com.acme.facility.model.TimeSlot;
import com.acme.facility.store.DataStore;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Answers "what is free?" questions: free windows for a room, rooms matching capacity/equipment/location needs,
 * and alternative rooms or times when a request conflicts. Everything is derived from the reservation index,
 * maintenance windows and blocked slots, so it is always consistent with the conflict engine.
 */
public final class AvailabilityService {

    public record Query(String requesterId, String office, TimeSlot slot, int attendees, Set<Equipment.Type> needs) {
        public Query {
            needs = needs == null ? Set.of() : Set.copyOf(needs);
        }
    }

    /** A room that satisfies a query, plus the portable equipment that would have to be added. */
    public record RoomOption(Facility room, List<String> portableEquipmentIds, int spareSeats) {}

    public record Alternative(Kind kind, String facilityId, String facilityName, TimeSlot slot, String note) {
        public enum Kind { OTHER_ROOM, OTHER_TIME }

        @Override
        public String toString() {
            return kind + ": " + facilityName + " " + slot + (note.isEmpty() ? "" : " - " + note);
        }
    }

    private final DataStore store;
    private final ReservationIndex index;
    private final ConflictEngine engine;
    private final Clock clock;

    public AvailabilityService(DataStore store, ReservationIndex index, ConflictEngine engine, Clock clock) {
        this.store = store;
        this.index = index;
        this.engine = engine;
        this.clock = clock;
    }

    /** True when the resource is active and has neither a reservation nor a block overlapping the slot. */
    public boolean isAvailable(String resourceId, TimeSlot slot) {
        Facility f = store.facility(resourceId);
        int buffer = 0;
        if (f != null) {
            if (f.status() != ResourceStatus.ACTIVE) return false;
            buffer = f.rules().bufferMinutes();
        } else {
            Equipment e = store.equipment(resourceId);
            if (e == null || e.status() != ResourceStatus.ACTIVE) return false;
        }
        for (Block b : store.blocksFor(resourceId)) {
            if (b.slot().overlaps(slot)) return false;
        }
        return index.findOverlapping(resourceId, slot, buffer, null).isEmpty();
    }

    /** Free windows of at least {@code minMinutes} inside the room's operating hours on {@code date}. */
    public List<TimeSlot> freeSlots(String facilityId, LocalDate date, int minMinutes) {
        Facility f = store.facility(facilityId);
        if (f == null || f.status() != ResourceStatus.ACTIVE) return List.of();
        BookingRules r = f.rules();
        if (!r.isOpenOn(date.getDayOfWeek())) return List.of();

        LocalDateTime now = LocalDateTime.now(clock).truncatedTo(ChronoUnit.MINUTES);
        LocalDateTime open = date.atTime(r.opens());
        LocalDateTime close = date.atTime(r.closes());
        if (!close.isAfter(now)) return List.of();
        if (open.isBefore(now)) open = now;
        if (!close.isAfter(open)) return List.of();

        TimeSlot day = new TimeSlot(open, close);
        List<TimeSlot> busy = new ArrayList<>();
        for (Booking b : index.findOverlapping(facilityId, day, r.bufferMinutes(), null)) {
            busy.add(b.slot().expand(r.bufferMinutes()));
        }
        for (Block b : store.blocksFor(facilityId)) {
            if (b.slot().overlaps(day)) busy.add(b.slot());
        }
        busy.sort(Comparator.naturalOrder());

        List<TimeSlot> free = new ArrayList<>();
        LocalDateTime cursor = open;
        for (TimeSlot b : busy) {
            if (b.start().isAfter(cursor)) {
                LocalDateTime end = b.start().isBefore(close) ? b.start() : close;
                addIfLongEnough(free, cursor, end, minMinutes);
            }
            if (b.end().isAfter(cursor)) cursor = b.end();
            if (!cursor.isBefore(close)) break;
        }
        if (cursor.isBefore(close)) addIfLongEnough(free, cursor, close, minMinutes);
        return free;
    }

    private static void addIfLongEnough(List<TimeSlot> out, LocalDateTime from, LocalDateTime to, int minMinutes) {
        if (to.isAfter(from) && Duration.between(from, to).toMinutes() >= minMinutes) {
            out.add(new TimeSlot(from, to));
        }
    }

    /**
     * Rooms that can host the query right now. Required equipment may be installed in the room or be portable
     * equipment of the same office that is free for the slot. Best fit (fewest spare seats) comes first.
     */
    public List<RoomOption> findRooms(Query q) {
        List<RoomOption> options = new ArrayList<>();
        for (Facility room : store.facilities()) {
            if (q.office() != null && !q.office().equals(room.office())) continue;

            Set<Equipment.Type> installed = new HashSet<>();
            for (Equipment e : store.equipmentIn(room.id())) {
                if (e.status() == ResourceStatus.ACTIVE) installed.add(e.type());
            }
            List<String> portable = new ArrayList<>();
            boolean satisfiable = true;
            for (Equipment.Type need : q.needs()) {
                if (installed.contains(need)) continue;
                Equipment unit = store.equipment().stream()
                        .filter(e -> !e.isFixed() && e.type() == need && e.office().equals(room.office()))
                        .filter(e -> !portable.contains(e.id()))
                        .filter(e -> isAvailable(e.id(), q.slot()))
                        .findFirst().orElse(null);
                if (unit == null) {
                    satisfiable = false;
                    break;
                }
                portable.add(unit.id());
            }
            if (!satisfiable) continue;

            ConflictEngine.Request req = new ConflictEngine.Request(q.requesterId(), room.id(), portable, q.slot(), q.attendees());
            if (engine.check(req, null).isEmpty()) {
                options.add(new RoomOption(room, portable, room.capacity() - q.attendees()));
            }
        }
        options.sort(Comparator.comparingInt((RoomOption o) -> o.spareSeats())
                .thenComparingInt(o -> o.portableEquipmentIds().size()));
        return options;
    }

    /**
     * Alternatives for a request that just conflicted: other rooms for the same time (matching capacity and the
     * equipment types asked for) and nearby times for the same resources. Never returns anything that would
     * itself conflict, because every candidate is verified with the conflict engine.
     */
    public List<Alternative> suggest(ConflictEngine.Request original, int maxPerKind) {
        List<Alternative> out = new ArrayList<>();
        Facility originalRoom = store.facility(original.facilityId());
        // Nothing sensible to suggest for a request that names no known room and no equipment.
        if (originalRoom == null && original.equipmentIds().isEmpty()) return out;

        // ---- other rooms, same time ------------------------------------------------------
        if (originalRoom != null) {
            Set<Equipment.Type> needs = new HashSet<>();
            for (String eid : original.equipmentIds()) {
                Equipment e = store.equipment(eid);
                if (e != null) needs.add(e.type());
            }
            Query q = new Query(original.requesterId(), originalRoom.office(), original.slot(), original.attendees(), needs);
            int added = 0;
            for (RoomOption o : findRooms(q)) {
                if (o.room().id().equals(originalRoom.id())) continue;
                String note = o.portableEquipmentIds().isEmpty() ? "" : "with " + o.portableEquipmentIds();
                out.add(new Alternative(Alternative.Kind.OTHER_ROOM, o.room().id(), o.room().name(), original.slot(), note));
                if (++added >= maxPerKind) break;
            }
        }

        // ---- same resources, nearby times --------------------------------------------------
        long dur = original.slot().minutes();
        Map<LocalDateTime, TimeSlot> candidates = new LinkedHashMap<>();
        for (int k = 1; k <= 8; k++) {
            addCandidate(candidates, original.slot().start().plusMinutes(30L * k), dur);
            addCandidate(candidates, original.slot().start().minusMinutes(30L * k), dur);
        }
        if (originalRoom != null) {
            for (TimeSlot w : freeSlots(originalRoom.id(), original.slot().date(), (int) dur)) {
                addCandidate(candidates, w.start(), dur);
                addCandidate(candidates, w.end().minusMinutes(dur), dur);
            }
        }
        List<TimeSlot> viable = new ArrayList<>();
        for (TimeSlot c : candidates.values()) {
            ConflictEngine.Request req = new ConflictEngine.Request(original.requesterId(), original.facilityId(),
                    original.equipmentIds(), c, original.attendees());
            if (engine.check(req, null).isEmpty()) viable.add(c);
        }
        LocalDateTime wanted = original.slot().start();
        viable.sort(Comparator.comparingLong((TimeSlot s) -> Math.abs(Duration.between(wanted, s.start()).toMinutes()))
                .thenComparing(Comparator.naturalOrder()));
        String name = originalRoom != null ? originalRoom.name() : String.join(",", original.equipmentIds());
        String id = originalRoom != null ? originalRoom.id() : original.equipmentIds().get(0);
        for (int i = 0; i < Math.min(maxPerKind, viable.size()); i++) {
            out.add(new Alternative(Alternative.Kind.OTHER_TIME, id, name, viable.get(i), ""));
        }
        return out;
    }

    private static void addCandidate(Map<LocalDateTime, TimeSlot> out, LocalDateTime start, long minutes) {
        out.putIfAbsent(start, new TimeSlot(start, start.plusMinutes(minutes)));
    }
}

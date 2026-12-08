package com.acme.facility.engine;

import com.acme.facility.model.Block;
import com.acme.facility.model.BookingRules;
import com.acme.facility.model.Booking;
import com.acme.facility.model.Employee;
import com.acme.facility.model.Equipment;
import com.acme.facility.model.Facility;
import com.acme.facility.model.ResourceStatus;
import com.acme.facility.model.TimeSlot;
import com.acme.facility.store.DataStore;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * The Facility Availability & Booking Conflict Engine.
 *
 * {@link #check} is a pure, read-only function: given a proposed booking it returns every reason it cannot be
 * accepted (an empty list means "free to book"). It validates, in this order:
 * requester and time sanity, role permissions, operating hours and days, duration, room status and capacity,
 * maintenance/blocked windows, overlapping reservations (with the room's turnaround buffer), and then the same
 * for each piece of equipment.
 *
 * The check itself takes no locks. Callers that want to COMMIT a booking must run check + index.add inside
 * {@link ResourceLocks} so two requests cannot both pass the check for the same slot.
 */
public final class ConflictEngine {

    /** A proposed booking, before it becomes a {@link Booking}. */
    public record Request(String requesterId, String facilityId, List<String> equipmentIds, TimeSlot slot, int attendees) {
        public Request {
            equipmentIds = equipmentIds == null ? List.of() : List.copyOf(new LinkedHashSet<>(equipmentIds));
        }

        public List<String> resourceIds() {
            List<String> ids = new ArrayList<>();
            if (facilityId != null) ids.add(facilityId);
            ids.addAll(equipmentIds);
            return ids;
        }
    }

    private final DataStore store;
    private final ReservationIndex index;
    private final Clock clock;

    public ConflictEngine(DataStore store, ReservationIndex index, Clock clock) {
        this.store = store;
        this.index = index;
        this.clock = clock;
    }

    public List<Conflict> check(Request r, String excludeBookingId) {
        return check(r, excludeBookingId, true);
    }

    /**
     * @param enforceAdvanceLimit false for the 2nd..nth meeting of a recurring series, which may legitimately lie
     *                            further ahead than a single booking is allowed to.
     */
    public List<Conflict> check(Request r, String excludeBookingId, boolean enforceAdvanceLimit) {
        List<Conflict> out = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now(clock);
        TimeSlot slot = r.slot();

        Employee who = store.employee(r.requesterId());
        if (who == null) {
            out.add(new Conflict(Conflict.Type.PERMISSION_DENIED, null, "Unknown employee " + r.requesterId(), null));
            return out;
        }
        if (r.facilityId() == null && r.equipmentIds().isEmpty()) {
            out.add(new Conflict(Conflict.Type.UNKNOWN_RESOURCE, null, "No room or equipment requested", null));
            return out;
        }

        // ---- time sanity ----------------------------------------------------------------
        if (slot.start().isBefore(now)) {
            out.add(new Conflict(Conflict.Type.IN_PAST, null, "Requested start " + slot.start() + " is in the past", null));
        }
        if (enforceAdvanceLimit && slot.date().isAfter(now.toLocalDate().plusDays(who.role().maxAdvanceDays()))) {
            out.add(new Conflict(Conflict.Type.ADVANCE_LIMIT_EXCEEDED, null,
                    who.role() + " may book at most " + who.role().maxAdvanceDays() + " days ahead", null));
        }

        // ---- which rule-set applies: the room's, or the standard one for equipment-only requests ----
        Facility room = null;
        BookingRules rules = BookingRules.standard();
        if (r.facilityId() != null) {
            room = store.facility(r.facilityId());
            if (room == null) {
                out.add(new Conflict(Conflict.Type.UNKNOWN_RESOURCE, r.facilityId(), "Unknown room " + r.facilityId(), null));
                return out;
            }
            rules = room.rules();
        }

        if (!who.role().atLeast(rules.minRole())) {
            out.add(new Conflict(Conflict.Type.PERMISSION_DENIED, r.facilityId(),
                    "Booking requires role " + rules.minRole() + " or higher (requester is " + who.role() + ")", null));
        }

        // ---- operating hours / days / duration -------------------------------------------
        if (!slot.singleDay()) {
            out.add(new Conflict(Conflict.Type.OUTSIDE_OPERATING_HOURS, r.facilityId(),
                    "A booking must start and end on the same day", null));
        } else if (!rules.isOpenOn(slot.date().getDayOfWeek())) {
            out.add(new Conflict(Conflict.Type.CLOSED_DAY, r.facilityId(),
                    "Not bookable on " + slot.date().getDayOfWeek(), null));
        } else if (slot.start().toLocalTime().isBefore(rules.opens()) || slot.end().toLocalTime().isAfter(rules.closes())) {
            out.add(new Conflict(Conflict.Type.OUTSIDE_OPERATING_HOURS, r.facilityId(),
                    "Bookable only between " + rules.opens() + " and " + rules.closes(), null));
        }
        if (slot.minutes() > rules.maxDurationMinutes()) {
            out.add(new Conflict(Conflict.Type.DURATION_EXCEEDED, r.facilityId(),
                    "Maximum booking length is " + rules.maxDurationMinutes() + " min (requested " + slot.minutes() + ")", null));
        }

        // ---- room ------------------------------------------------------------------------
        if (room != null) {
            if (room.status() != ResourceStatus.ACTIVE) {
                out.add(new Conflict(Conflict.Type.RESOURCE_UNAVAILABLE, room.id(),
                        room.name() + " is " + room.status(), null));
            }
            if (r.attendees() > room.capacity()) {
                out.add(new Conflict(Conflict.Type.CAPACITY_EXCEEDED, room.id(),
                        room.name() + " seats " + room.capacity() + " but " + r.attendees() + " attendees were requested", null));
            }
            checkCalendar(out, room.id(), room.name(), slot, rules.bufferMinutes(), excludeBookingId,
                    Conflict.Type.ROOM_BOOKED);
        }

        // ---- equipment ---------------------------------------------------------------------
        for (String eid : r.equipmentIds()) {
            Equipment eq = store.equipment(eid);
            if (eq == null) {
                out.add(new Conflict(Conflict.Type.UNKNOWN_RESOURCE, eid, "Unknown equipment " + eid, null));
                continue;
            }
            if (eq.status() != ResourceStatus.ACTIVE) {
                out.add(new Conflict(Conflict.Type.RESOURCE_UNAVAILABLE, eid, eq.name() + " is " + eq.status(), null));
            }
            if (eq.isFixed() && !eq.homeFacilityId().equals(r.facilityId())) {
                out.add(new Conflict(Conflict.Type.FIXED_EQUIPMENT_NOT_SEPARATE, eid,
                        eq.name() + " is installed in " + eq.homeFacilityId() + " and can only be used with that room", null));
            }
            if (!eq.isFixed() && room != null && !eq.office().equals(room.office())) {
                out.add(new Conflict(Conflict.Type.EQUIPMENT_LOCATION_MISMATCH, eid,
                        eq.name() + " belongs to " + eq.office() + " but the room is in " + room.office(), null));
            }
            checkCalendar(out, eid, eq.name(), slot, 0, excludeBookingId, Conflict.Type.EQUIPMENT_BOOKED);
        }
        return out;
    }

    private void checkCalendar(List<Conflict> out, String resourceId, String name, TimeSlot slot, int buffer,
                               String excludeBookingId, Conflict.Type bookedType) {
        for (Block block : store.blocksFor(resourceId)) {
            if (block.slot().overlaps(slot)) {
                Conflict.Type t = block.type() == Block.Type.MAINTENANCE ? Conflict.Type.MAINTENANCE : Conflict.Type.BLOCKED_SLOT;
                out.add(new Conflict(t, resourceId,
                        name + " is " + (t == Conflict.Type.MAINTENANCE ? "under maintenance" : "blocked") + " during "
                                + block.slot() + " (" + block.reason() + ")", null));
            }
        }
        for (Booking existing : index.findOverlapping(resourceId, slot, buffer, excludeBookingId)) {
            boolean hardOverlap = existing.slot().overlaps(slot);
            out.add(new Conflict(bookedType, resourceId,
                    name + (hardOverlap ? " is already booked " : " needs a " + buffer + "-minute turnaround after/before ")
                            + existing.slot() + " (" + existing.id() + ")", existing.id()));
        }
    }
}

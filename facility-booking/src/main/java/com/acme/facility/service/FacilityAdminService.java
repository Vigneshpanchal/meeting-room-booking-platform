package com.acme.facility.service;

import com.acme.facility.engine.ReservationIndex;
import com.acme.facility.engine.ResourceLocks;
import com.acme.facility.model.AuditEntry.Action;
import com.acme.facility.model.Block;
import com.acme.facility.model.Booking;
import com.acme.facility.model.Employee;
import com.acme.facility.model.Equipment;
import com.acme.facility.model.Facility;
import com.acme.facility.model.ResourceStatus;
import com.acme.facility.model.Role;
import com.acme.facility.model.TimeSlot;
import com.acme.facility.store.DataStore;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Facility, equipment and employee master data plus maintenance windows and blocked slots.
 * Only the facility team and admins may change facility data. Because new blocks can collide with bookings that
 * already exist, adding one reports the affected bookings and can optionally cancel them.
 */
public final class FacilityAdminService {

    public record BlockResult(Block block, List<Booking> affected, List<Booking> cancelled) {}

    private final DataStore store;
    private final ReservationIndex index;
    private final ResourceLocks locks;
    private final BookingService bookings;
    private final AuditService audit;
    private final Clock clock;

    public FacilityAdminService(DataStore store, ReservationIndex index, ResourceLocks locks, BookingService bookings,
                                AuditService audit, Clock clock) {
        this.store = store;
        this.index = index;
        this.locks = locks;
        this.bookings = bookings;
        this.audit = audit;
        this.clock = clock;
    }

    public void addEmployee(Employee e, String actorId) {
        store.put(e);
        audit.record(actorId, Action.EMPLOYEE_CREATED, "EMPLOYEE", e.id(), e.name() + " " + e.role());
    }

    public void addFacility(Facility f, String actorId) {
        requireStaff(actorId);
        store.put(f);
        audit.record(actorId, Action.FACILITY_CREATED, "FACILITY", f.id(), f.name() + " cap " + f.capacity() + " " + f.location());
    }

    public void addEquipment(Equipment e, String actorId) {
        requireStaff(actorId);
        store.put(e);
        audit.record(actorId, Action.EQUIPMENT_CREATED, "EQUIPMENT", e.id(), e.name() + (e.isFixed() ? " fixed in " + e.homeFacilityId() : " portable"));
    }

    /** Changes a room's status; returns the future bookings that are now affected (they are not cancelled). */
    public List<Booking> setFacilityStatus(String facilityId, ResourceStatus status, String actorId) {
        requireStaff(actorId);
        Facility f = store.facility(facilityId);
        if (f == null) throw new PlatformException("Unknown facility " + facilityId);
        return locks.withLocks(List.of(facilityId), () -> {
            ResourceStatus old = f.status();
            f.setStatus(status);
            audit.record(actorId, Action.STATUS_CHANGED, "FACILITY", facilityId, old + " -> " + status);
            return status == ResourceStatus.ACTIVE ? List.<Booking>of() : futureBookings(facilityId);
        });
    }

    public List<Booking> setEquipmentStatus(String equipmentId, ResourceStatus status, String actorId) {
        requireStaff(actorId);
        Equipment e = store.equipment(equipmentId);
        if (e == null) throw new PlatformException("Unknown equipment " + equipmentId);
        return locks.withLocks(List.of(equipmentId), () -> {
            ResourceStatus old = e.status();
            e.setStatus(status);
            audit.record(actorId, Action.STATUS_CHANGED, "EQUIPMENT", equipmentId, old + " -> " + status);
            return status == ResourceStatus.ACTIVE ? List.<Booking>of() : futureBookings(equipmentId);
        });
    }

    /** Adds a maintenance window or blocked slot for a room or a piece of equipment. */
    public BlockResult addBlock(String resourceId, TimeSlot slot, Block.Type type, String reason, String actorId,
                                boolean cancelAffected) {
        requireStaff(actorId);
        if (store.facility(resourceId) == null && store.equipment(resourceId) == null) {
            throw new PlatformException("Unknown resource " + resourceId);
        }
        Block block = new Block(store.nextId("BL"), resourceId, slot, type, reason, actorId);
        List<Booking> affected = locks.withLocks(List.of(resourceId), () -> {
            store.put(block);
            audit.record(actorId, Action.BLOCK_ADDED, "RESOURCE", resourceId, type + " " + slot + " " + reason);
            return new ArrayList<>(index.findOverlapping(resourceId, slot, 0, null));
        });
        List<Booking> cancelled = new ArrayList<>();
        if (cancelAffected) {
            for (Booking b : affected) {
                cancelled.add(bookings.cancel(b.id(), actorId, "Resource unavailable: " + reason));
            }
        }
        return new BlockResult(block, affected, cancelled);
    }

    public void removeBlock(String blockId, String actorId) {
        requireStaff(actorId);
        Block b = store.block(blockId);
        if (b == null) throw new PlatformException("Unknown block " + blockId);
        locks.withLocks(List.of(b.resourceId()), () -> {
            store.removeBlock(blockId);
            audit.record(actorId, Action.BLOCK_REMOVED, "RESOURCE", b.resourceId(), b.type() + " " + b.slot());
        });
    }

    // ---- helpers -----------------------------------------------------------------------------------
    private List<Booking> futureBookings(String resourceId) {
        LocalDateTime now = LocalDateTime.now(clock);
        return index.active(resourceId).stream().filter(b -> b.slot().start().isAfter(now)).toList();
    }

    private void requireStaff(String actorId) {
        Employee e = store.employee(actorId);
        if (e == null || !e.role().atLeast(Role.FACILITY_TEAM)) {
            throw new PlatformException("Only the facility team or an admin may change facility data");
        }
    }
}

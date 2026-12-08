package com.acme.facility.store;

import com.acme.facility.model.ApprovalRequest;
import com.acme.facility.model.Block;
import com.acme.facility.model.Booking;
import com.acme.facility.model.Employee;
import com.acme.facility.model.Equipment;
import com.acme.facility.model.Facility;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe in-memory persistence. It is the single seam to replace with a database
 * (JDBC / JPA) in a production deployment; the rest of the platform only talks to this class.
 */
public final class DataStore {

    private final Map<String, Employee> employees = new ConcurrentHashMap<>();
    private final Map<String, Facility> facilities = new ConcurrentHashMap<>();
    private final Map<String, Equipment> equipment = new ConcurrentHashMap<>();
    private final Map<String, Booking> bookings = new ConcurrentHashMap<>();
    private final Map<String, ApprovalRequest> approvals = new ConcurrentHashMap<>();
    private final Map<String, Block> blocksById = new ConcurrentHashMap<>();
    private final Map<String, List<Block>> blocksByResource = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> counters = new ConcurrentHashMap<>();

    public String nextId(String prefix) {
        long n = counters.computeIfAbsent(prefix, k -> new AtomicLong()).incrementAndGet();
        return String.format("%s-%06d", prefix, n);
    }

    // ---- employees -------------------------------------------------------------------
    public void put(Employee e) { employees.put(e.id(), e); }
    public Employee employee(String id) { return id == null ? null : employees.get(id); }
    public Collection<Employee> employees() { return employees.values(); }

    // ---- facilities ------------------------------------------------------------------
    public void put(Facility f) { facilities.put(f.id(), f); }
    public Facility facility(String id) { return id == null ? null : facilities.get(id); }
    public List<Facility> facilities() {
        List<Facility> l = new ArrayList<>(facilities.values());
        l.sort(Comparator.comparing(Facility::id));
        return l;
    }

    // ---- equipment -------------------------------------------------------------------
    public void put(Equipment e) { equipment.put(e.id(), e); }
    public Equipment equipment(String id) { return id == null ? null : equipment.get(id); }
    public List<Equipment> equipment() {
        List<Equipment> l = new ArrayList<>(equipment.values());
        l.sort(Comparator.comparing(Equipment::id));
        return l;
    }
    public List<Equipment> equipmentIn(String facilityId) {
        return equipment().stream().filter(e -> facilityId.equals(e.homeFacilityId())).toList();
    }

    // ---- bookings --------------------------------------------------------------------
    public void put(Booking b) { bookings.put(b.id(), b); }
    public Booking booking(String id) { return id == null ? null : bookings.get(id); }
    public Collection<Booking> bookings() { return bookings.values(); }
    public List<Booking> bookingsOfSeries(String seriesId) {
        return bookings.values().stream()
                .filter(b -> seriesId.equals(b.seriesId()))
                .sorted(Comparator.comparingInt(Booking::occurrence))
                .toList();
    }

    // ---- approvals -------------------------------------------------------------------
    public void put(ApprovalRequest a) { approvals.put(a.id(), a); }
    public ApprovalRequest approval(String id) { return id == null ? null : approvals.get(id); }
    public Collection<ApprovalRequest> approvals() { return approvals.values(); }
    public List<ApprovalRequest> approvalsForBooking(String bookingId) {
        return approvals.values().stream()
                .filter(a -> a.bookingIds().contains(bookingId))
                .sorted(Comparator.comparing(ApprovalRequest::id))
                .toList();
    }

    // ---- blocks (maintenance windows and blocked slots) -------------------------------
    public void put(Block b) {
        blocksById.put(b.id(), b);
        blocksByResource.computeIfAbsent(b.resourceId(), k -> new CopyOnWriteArrayList<>()).add(b);
    }
    public Block removeBlock(String id) {
        Block b = blocksById.remove(id);
        if (b != null) {
            List<Block> l = blocksByResource.get(b.resourceId());
            if (l != null) l.remove(b);
        }
        return b;
    }
    public Block block(String id) { return blocksById.get(id); }
    public List<Block> blocksFor(String resourceId) {
        List<Block> l = blocksByResource.get(resourceId);
        return l == null ? List.of() : l;
    }
}

package com.acme.facility.model;

import java.util.Objects;

/** A bookable room / hall in an office. */
public final class Facility {

    public enum Kind { MEETING_ROOM, CONFERENCE_HALL, TRAINING_ROOM, BOARDROOM }

    private final String id;
    private final String name;
    private final String office;
    private final int floor;
    private final Kind kind;
    private final int capacity;
    private volatile ResourceStatus status = ResourceStatus.ACTIVE;
    private volatile BookingRules rules;

    public Facility(String id, String name, String office, int floor, Kind kind, int capacity, BookingRules rules) {
        this.id = Objects.requireNonNull(id);
        this.name = Objects.requireNonNull(name);
        this.office = Objects.requireNonNull(office);
        this.floor = floor;
        this.kind = Objects.requireNonNull(kind);
        if (capacity <= 0) throw new IllegalArgumentException("capacity must be positive");
        this.capacity = capacity;
        this.rules = Objects.requireNonNull(rules);
    }

    public String id() { return id; }
    public String name() { return name; }
    public String office() { return office; }
    public int floor() { return floor; }
    public Kind kind() { return kind; }
    public int capacity() { return capacity; }
    public ResourceStatus status() { return status; }
    public BookingRules rules() { return rules; }

    public void setStatus(ResourceStatus status) { this.status = Objects.requireNonNull(status); }
    public void setRules(BookingRules rules) { this.rules = Objects.requireNonNull(rules); }

    public String location() { return office + ", floor " + floor; }

    @Override
    public String toString() {
        return name + " [" + id + ", cap " + capacity + ", " + office + "]";
    }
}

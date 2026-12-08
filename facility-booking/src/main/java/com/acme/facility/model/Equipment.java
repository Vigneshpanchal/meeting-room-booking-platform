package com.acme.facility.model;

import java.util.Objects;

/**
 * Shared equipment. Equipment with a {@code homeFacilityId} is installed in that room
 * ("fixed") and can only be used together with it. Equipment without one is portable:
 * it can be reserved separately and used in any room of the same office.
 */
public final class Equipment {

    public enum Type { PROJECTOR, MICROPHONE, VIDEO_CONFERENCING, SPEAKERPHONE, SMART_DISPLAY }

    private final String id;
    private final String name;
    private final Type type;
    private final String office;
    private final String homeFacilityId; // null => portable
    private volatile ResourceStatus status = ResourceStatus.ACTIVE;

    public Equipment(String id, String name, Type type, String office, String homeFacilityId) {
        this.id = Objects.requireNonNull(id);
        this.name = Objects.requireNonNull(name);
        this.type = Objects.requireNonNull(type);
        this.office = Objects.requireNonNull(office);
        this.homeFacilityId = homeFacilityId;
    }

    public String id() { return id; }
    public String name() { return name; }
    public Type type() { return type; }
    public String office() { return office; }
    public String homeFacilityId() { return homeFacilityId; }
    public boolean isFixed() { return homeFacilityId != null; }
    public ResourceStatus status() { return status; }
    public void setStatus(ResourceStatus status) { this.status = Objects.requireNonNull(status); }

    @Override
    public String toString() {
        return name + " [" + id + (isFixed() ? ", fixed in " + homeFacilityId : ", portable") + "]";
    }
}

package com.acme.facility.model;

/**
 * Employee roles. A role determines booking permissions (how far ahead one may book,
 * how long a recurring series may be) and whether the holder may decide approvals.
 * The declaration order is the authority order: later roles outrank earlier ones.
 */
public enum Role {
    EMPLOYEE(30, 12, false),
    MANAGER(60, 26, true),
    FACILITY_TEAM(90, 52, true),
    ADMIN(365, 104, true);

    private final int maxAdvanceDays;
    private final int maxRecurrences;
    private final boolean canApprove;

    Role(int maxAdvanceDays, int maxRecurrences, boolean canApprove) {
        this.maxAdvanceDays = maxAdvanceDays;
        this.maxRecurrences = maxRecurrences;
        this.canApprove = canApprove;
    }

    public int maxAdvanceDays() { return maxAdvanceDays; }
    public int maxRecurrences() { return maxRecurrences; }
    public boolean canApprove() { return canApprove; }

    public boolean atLeast(Role other) { return this.ordinal() >= other.ordinal(); }
}

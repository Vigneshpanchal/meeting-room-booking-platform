package com.acme.facility.model;

import java.util.List;
import java.util.function.Predicate;

/**
 * A configurable routing rule: when {@code condition} matches a booking request, a decision by
 * {@code approverRole} is required before the booking is confirmed.
 */
public record ApprovalRule(String id, String name, Role approverRole, Predicate<Context> condition) {

    /** Everything a rule may look at. {@code sample} is the first (or only) booking of the request. */
    public record Context(Booking sample, Employee requester, Facility facility, List<Equipment> equipment, int occurrences) {}

    public boolean matches(Context ctx) {
        return condition.test(ctx);
    }

    /** Facilities flagged "requires approval" in their booking rules (boardroom, executive suites ...). */
    public static ApprovalRule specialFacility(Role approver) {
        return new ApprovalRule("R-SPECIAL", "Special facility", approver,
                c -> c.facility() != null && c.facility().rules().requiresApproval());
    }

    /** Large rooms are scarce, so booking them needs sign-off. */
    public static ApprovalRule capacityAtLeast(int seats, Role approver) {
        return new ApprovalRule("R-CAP-" + seats, "High-capacity room (>= " + seats + " seats)", approver,
                c -> c.facility() != null && c.facility().capacity() >= seats);
    }

    public static ApprovalRule longDuration(int minutes, Role approver) {
        return new ApprovalRule("R-DUR-" + minutes, "Long booking (>= " + minutes + " min)", approver,
                c -> c.sample().slot().minutes() >= minutes);
    }

    public static ApprovalRule equipmentType(Equipment.Type type, Role approver) {
        return new ApprovalRule("R-EQ-" + type, "Special equipment (" + type + ")", approver,
                c -> c.equipment().stream().anyMatch(e -> e.type() == type));
    }

    public static ApprovalRule largeSeries(int occurrences, Role approver) {
        return new ApprovalRule("R-SERIES-" + occurrences, "Long recurring series (>= " + occurrences + " meetings)", approver,
                c -> c.occurrences() >= occurrences);
    }
}

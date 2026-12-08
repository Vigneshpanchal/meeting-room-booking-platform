package com.acme.facility.service;

import com.acme.facility.model.Booking;
import com.acme.facility.model.Employee;
import com.acme.facility.model.Role;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * Cancellation rules.
 * - only the requester, the facility team or an admin may cancel;
 * - a booking that has started (or finished) can no longer be cancelled;
 * - the requester cancelling closer than {@code freeCancellationHours} before the start is allowed but flagged
 *   as a late cancellation (it feeds the cancellation-rate analytics);
 * - facility staff cancelling on someone's behalf (e.g. for maintenance) is never counted as late.
 */
public final class CancellationPolicy {

    public record Decision(boolean allowed, boolean late, String reason) {
        static Decision deny(String why) { return new Decision(false, false, why); }
        static Decision allow(boolean late) { return new Decision(true, late, ""); }
    }

    private final int freeCancellationHours;

    public CancellationPolicy(int freeCancellationHours) {
        this.freeCancellationHours = freeCancellationHours;
    }

    public int freeCancellationHours() { return freeCancellationHours; }

    public Decision evaluate(Booking b, Employee actor, LocalDateTime now) {
        if (!b.status().holdsResources()) {
            return Decision.deny("Booking " + b.id() + " is already " + b.status());
        }
        boolean owner = b.requesterId().equals(actor.id());
        boolean staff = actor.role().atLeast(Role.FACILITY_TEAM);
        if (!owner && !staff) {
            return Decision.deny(actor.name() + " is not allowed to cancel booking " + b.id());
        }
        if (!b.slot().start().isAfter(now)) {
            return Decision.deny("Booking " + b.id() + " has already started and can no longer be cancelled");
        }
        boolean late = owner && Duration.between(now, b.slot().start()).toHours() < freeCancellationHours;
        return Decision.allow(late);
    }
}

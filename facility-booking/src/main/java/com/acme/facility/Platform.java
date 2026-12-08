package com.acme.facility;

import com.acme.facility.engine.AvailabilityService;
import com.acme.facility.engine.ConflictEngine;
import com.acme.facility.engine.ReservationIndex;
import com.acme.facility.engine.ResourceLocks;
import com.acme.facility.model.ApprovalRule;
import com.acme.facility.model.Role;
import com.acme.facility.service.AnalyticsService;
import com.acme.facility.service.ApprovalService;
import com.acme.facility.service.AuditService;
import com.acme.facility.service.BookingService;
import com.acme.facility.service.CancellationPolicy;
import com.acme.facility.service.FacilityAdminService;
import com.acme.facility.service.RecurringBookingService;
import com.acme.facility.store.DataStore;

import java.time.Clock;
import java.util.List;

/** Composition root: wires every module together. */
public final class Platform {

    public final Clock clock;
    public final DataStore store = new DataStore();
    public final ReservationIndex index = new ReservationIndex();
    public final ResourceLocks locks = new ResourceLocks();
    public final AuditService audit;
    public final ConflictEngine engine;
    public final AvailabilityService availability;
    public final ApprovalService approvals;
    public final BookingService bookings;
    public final RecurringBookingService recurring;
    public final FacilityAdminService admin;
    public final AnalyticsService analytics;

    public Platform(Clock clock, List<ApprovalRule> rules, int freeCancellationHours) {
        this.clock = clock;
        this.audit = new AuditService(clock);
        this.engine = new ConflictEngine(store, index, clock);
        this.availability = new AvailabilityService(store, index, engine, clock);
        this.approvals = new ApprovalService(store, index, locks, audit, clock, rules);
        this.bookings = new BookingService(store, index, locks, engine, availability, approvals, audit,
                new CancellationPolicy(freeCancellationHours), clock);
        this.recurring = new RecurringBookingService(store, engine, availability, bookings, audit);
        this.admin = new FacilityAdminService(store, index, locks, bookings, audit, clock);
        this.analytics = new AnalyticsService(store);
    }

    /** Default governance: special rooms and big rooms need the facility team, half-day+ bookings need a manager. */
    public static List<ApprovalRule> defaultRules() {
        return List.of(
                ApprovalRule.specialFacility(Role.FACILITY_TEAM),
                ApprovalRule.capacityAtLeast(20, Role.FACILITY_TEAM),
                ApprovalRule.longDuration(240, Role.MANAGER),
                ApprovalRule.largeSeries(10, Role.FACILITY_TEAM));
    }

    public static Platform withDefaults(Clock clock) {
        return new Platform(clock, defaultRules(), 24);
    }
}

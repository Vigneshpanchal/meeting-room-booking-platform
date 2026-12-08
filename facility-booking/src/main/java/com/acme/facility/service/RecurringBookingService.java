package com.acme.facility.service;

import com.acme.facility.engine.AvailabilityService;
import com.acme.facility.engine.AvailabilityService.Alternative;
import com.acme.facility.engine.Conflict;
import com.acme.facility.engine.ConflictEngine;
import com.acme.facility.model.ApprovalRequest;
import com.acme.facility.model.AuditEntry.Action;
import com.acme.facility.model.Booking;
import com.acme.facility.model.Employee;
import com.acme.facility.model.RecurrenceRule;
import com.acme.facility.model.TimeSlot;
import com.acme.facility.service.BookingService.BookingRequest;
import com.acme.facility.service.BookingService.ConflictMode;
import com.acme.facility.service.BookingService.Rejection;
import com.acme.facility.store.DataStore;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Recurring bookings. A series is expanded into concrete occurrences, each occurrence is validated against the
 * conflict engine, and the user sees every conflict BEFORE confirming (preview). Confirmation is either
 * ALL_OR_NOTHING (default) or SKIP_CONFLICTS (book what is free, report the rest).
 */
public final class RecurringBookingService {

    public static final int HARD_LIMIT = 104;

    public record SeriesRequest(BookingRequest first, RecurrenceRule rule, ConflictMode mode) {}

    public record OccurrencePreview(int index, TimeSlot slot, List<Conflict> conflicts, List<Alternative> alternatives) {
        public boolean available() { return conflicts.isEmpty(); }
    }

    public record SeriesPreview(List<OccurrencePreview> occurrences, List<String> errors) {
        public boolean allAvailable() { return errors.isEmpty() && occurrences.stream().allMatch(OccurrencePreview::available); }
        public long conflictCount() { return occurrences.stream().filter(o -> !o.available()).count(); }
    }

    public record SeriesResult(String seriesId, List<Booking> created, List<Rejection> skipped,
                               List<ApprovalRequest> approvals, List<String> errors) {
        public boolean success() { return errors.isEmpty() && !created.isEmpty(); }
    }

    private final DataStore store;
    private final ConflictEngine engine;
    private final AvailabilityService availability;
    private final BookingService bookings;
    private final AuditService audit;

    public RecurringBookingService(DataStore store, ConflictEngine engine, AvailabilityService availability,
                                   BookingService bookings, AuditService audit) {
        this.store = store;
        this.engine = engine;
        this.availability = availability;
        this.bookings = bookings;
        this.audit = audit;
    }

    /** Read-only: shows which occurrences are free and which conflict (with suggested alternatives). */
    public SeriesPreview preview(SeriesRequest sr) {
        List<String> errors = new ArrayList<>();
        List<BookingRequest> reqs = expand(sr, errors);
        List<OccurrencePreview> out = new ArrayList<>();
        for (int i = 0; i < reqs.size(); i++) {
            BookingRequest r = reqs.get(i);
            List<Conflict> c = engine.check(r.toEngineRequest(), null, i == 0);
            List<Alternative> alts = c.isEmpty() ? List.of() : availability.suggest(r.toEngineRequest(), 2);
            out.add(new OccurrencePreview(i + 1, r.slot(), c, alts));
        }
        return new SeriesPreview(out, errors);
    }

    public SeriesResult create(SeriesRequest sr) {
        List<String> errors = new ArrayList<>();
        List<BookingRequest> reqs = expand(sr, errors);
        if (!errors.isEmpty()) return new SeriesResult(null, List.of(), List.of(), List.of(), errors);

        String seriesId = "SER-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        BookingService.BatchResult r = bookings.placeAll(reqs, seriesId, sr.mode());
        if (!r.created().isEmpty()) {
            audit.record(sr.first().requesterId(), Action.SERIES_CREATED, "SERIES", seriesId,
                    r.created().size() + " of " + reqs.size() + " occurrences booked, " + r.rejected().size() + " skipped; "
                            + sr.rule().frequency() + " every " + sr.rule().interval());
        }
        return new SeriesResult(seriesId, r.created(), r.rejected(), r.approvals(), List.of());
    }

    public List<Booking> cancelSeries(String seriesId, String actorId, String reason) {
        return bookings.cancelSeries(seriesId, actorId, reason);
    }

    // ---- expansion ---------------------------------------------------------------------------------
    private List<BookingRequest> expand(SeriesRequest sr, List<String> errors) {
        BookingRequest first = sr.first();
        Employee who = store.employee(first.requesterId());
        if (who == null) {
            errors.add("Unknown employee " + first.requesterId());
            return List.of();
        }
        List<LocalDate> dates = sr.rule().dates(first.slot().date());
        if (dates.isEmpty()) {
            errors.add("The recurrence rule produces no dates");
            return List.of();
        }
        int limit = Math.min(who.role().maxRecurrences(), HARD_LIMIT);
        if (dates.size() > limit) {
            errors.add(who.role() + " may book at most " + limit + " occurrences in one series (requested " + dates.size() + ")");
            return List.of();
        }
        long days = 0;
        List<BookingRequest> out = new ArrayList<>();
        for (LocalDate d : dates) {
            days = java.time.temporal.ChronoUnit.DAYS.between(first.slot().date(), d);
            TimeSlot slot = first.slot().plusDays(days);
            out.add(new BookingRequest(first.requesterId(), first.purpose(), first.facilityId(), first.equipmentIds(),
                    slot, first.attendees()));
        }
        return out;
    }
}

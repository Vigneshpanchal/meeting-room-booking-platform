package com.acme.facility.model;

import java.time.DayOfWeek;
import java.time.LocalTime;
import java.util.Objects;
import java.util.Set;

/**
 * Per-facility booking rules: operating hours/days, maximum length of one booking,
 * the turnaround buffer enforced between consecutive bookings, the minimum role allowed
 * to book, and whether every booking of this facility needs approval ("special facility").
 */
public record BookingRules(LocalTime opens,
                           LocalTime closes,
                           int maxDurationMinutes,
                           int bufferMinutes,
                           Role minRole,
                           boolean requiresApproval,
                           Set<DayOfWeek> openDays) {

    public static final Set<DayOfWeek> WEEKDAYS =
            Set.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY);

    public BookingRules {
        Objects.requireNonNull(opens);
        Objects.requireNonNull(closes);
        Objects.requireNonNull(minRole);
        if (!closes.isAfter(opens)) throw new IllegalArgumentException("closes must be after opens");
        if (maxDurationMinutes <= 0) throw new IllegalArgumentException("maxDurationMinutes must be positive");
        if (bufferMinutes < 0) throw new IllegalArgumentException("bufferMinutes must not be negative");
        openDays = Set.copyOf(openDays);
    }

    public static BookingRules standard() {
        return new BookingRules(LocalTime.of(8, 0), LocalTime.of(20, 0), 240, 10, Role.EMPLOYEE, false, WEEKDAYS);
    }

    public BookingRules withBuffer(int minutes) {
        return new BookingRules(opens, closes, maxDurationMinutes, minutes, minRole, requiresApproval, openDays);
    }

    public BookingRules withMaxDuration(int minutes) {
        return new BookingRules(opens, closes, minutes, bufferMinutes, minRole, requiresApproval, openDays);
    }

    public BookingRules withMinRole(Role role) {
        return new BookingRules(opens, closes, maxDurationMinutes, bufferMinutes, role, requiresApproval, openDays);
    }

    public BookingRules withApproval(boolean required) {
        return new BookingRules(opens, closes, maxDurationMinutes, bufferMinutes, minRole, required, openDays);
    }

    public BookingRules withHours(LocalTime from, LocalTime to) {
        return new BookingRules(from, to, maxDurationMinutes, bufferMinutes, minRole, requiresApproval, openDays);
    }

    public boolean isOpenOn(DayOfWeek day) {
        return openDays.contains(day);
    }

    public long dailyMinutes() {
        return java.time.Duration.between(opens, closes).toMinutes();
    }
}

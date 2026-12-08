package com.acme.facility.model;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Objects;

/**
 * A half-open time interval [start, end). Half-open semantics mean two back-to-back
 * slots (10:00-11:00 and 11:00-12:00) do NOT overlap, which is the behaviour users expect.
 */
public record TimeSlot(LocalDateTime start, LocalDateTime end) implements Comparable<TimeSlot> {

    private static final DateTimeFormatter FULL = DateTimeFormatter.ofPattern("EEE dd-MMM-yyyy HH:mm", Locale.ENGLISH);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH);

    public TimeSlot {
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(end, "end");
        if (!end.isAfter(start)) {
            throw new IllegalArgumentException("Slot end must be after start: " + start + " .. " + end);
        }
    }

    public static TimeSlot of(LocalDate date, LocalTime from, LocalTime to) {
        return new TimeSlot(date.atTime(from), date.atTime(to));
    }

    public boolean overlaps(TimeSlot other) {
        return start.isBefore(other.end) && other.start.isBefore(end);
    }

    public long minutes() {
        return Duration.between(start, end).toMinutes();
    }

    public long overlapMinutes(TimeSlot other) {
        LocalDateTime s = start.isAfter(other.start) ? start : other.start;
        LocalDateTime e = end.isBefore(other.end) ? end : other.end;
        return e.isAfter(s) ? Duration.between(s, e).toMinutes() : 0;
    }

    /** Grows the slot by {@code minutes} on both sides (used for cleaning/turnaround buffers). */
    public TimeSlot expand(int minutes) {
        return new TimeSlot(start.minusMinutes(minutes), end.plusMinutes(minutes));
    }

    public TimeSlot plusDays(long days) {
        return new TimeSlot(start.plusDays(days), end.plusDays(days));
    }

    public LocalDate date() {
        return start.toLocalDate();
    }

    public boolean singleDay() {
        return start.toLocalDate().equals(end.toLocalDate());
    }

    @Override
    public int compareTo(TimeSlot o) {
        int c = start.compareTo(o.start);
        return c != 0 ? c : end.compareTo(o.end);
    }

    @Override
    public String toString() {
        if (singleDay()) {
            return FULL.format(start) + "-" + TIME.format(end);
        }
        return FULL.format(start) + " -> " + FULL.format(end);
    }
}

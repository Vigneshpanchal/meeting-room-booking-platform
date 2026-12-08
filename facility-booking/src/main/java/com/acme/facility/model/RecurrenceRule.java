package com.acme.facility.model;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * How a meeting repeats. Ends by {@code count} (number of occurrences) and/or {@code until} (last date, inclusive).
 */
public record RecurrenceRule(Frequency frequency, int interval, Set<DayOfWeek> daysOfWeek, LocalDate until, Integer count) {

    public enum Frequency { DAILY, WEEKLY, MONTHLY }

    private static final int SAFETY_LIMIT = 1000;

    public RecurrenceRule {
        if (frequency == null) throw new IllegalArgumentException("frequency required");
        if (interval < 1) throw new IllegalArgumentException("interval must be >= 1");
        if (until == null && count == null) throw new IllegalArgumentException("either until or count is required");
        if (count != null && count < 1) throw new IllegalArgumentException("count must be >= 1");
        daysOfWeek = daysOfWeek == null ? Set.of() : Set.copyOf(daysOfWeek);
    }

    public static RecurrenceRule weekly(int interval, Set<DayOfWeek> days, int count) {
        return new RecurrenceRule(Frequency.WEEKLY, interval, days, null, count);
    }

    public static RecurrenceRule daily(int interval, int count) {
        return new RecurrenceRule(Frequency.DAILY, interval, Set.of(), null, count);
    }

    public static RecurrenceRule monthly(int interval, int count) {
        return new RecurrenceRule(Frequency.MONTHLY, interval, Set.of(), null, count);
    }

    /** Expands the rule into concrete dates, starting with {@code start} (when it matches the pattern). */
    public List<LocalDate> dates(LocalDate start) {
        List<LocalDate> out = new ArrayList<>();
        int limit = count != null ? count : SAFETY_LIMIT;
        switch (frequency) {
            case DAILY -> {
                for (int i = 0; i < SAFETY_LIMIT && out.size() < limit; i++) {
                    LocalDate d = start.plusDays((long) i * interval);
                    if (until != null && d.isAfter(until)) break;
                    out.add(d);
                }
            }
            case WEEKLY -> {
                Set<DayOfWeek> days = daysOfWeek.isEmpty() ? Set.of(start.getDayOfWeek()) : daysOfWeek;
                LocalDate monday = start.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                outer:
                for (int w = 0; w < SAFETY_LIMIT; w++) {
                    LocalDate weekStart = monday.plusWeeks((long) w * interval);
                    for (DayOfWeek dow : DayOfWeek.values()) {
                        if (!days.contains(dow)) continue;
                        LocalDate d = weekStart.plusDays(dow.getValue() - 1L);
                        if (d.isBefore(start)) continue;
                        if (until != null && d.isAfter(until)) break outer;
                        if (out.size() >= limit) break outer;
                        out.add(d);
                    }
                }
            }
            case MONTHLY -> {
                for (int i = 0; i < SAFETY_LIMIT && out.size() < limit; i++) {
                    LocalDate d = start.plusMonths((long) i * interval);
                    if (until != null && d.isAfter(until)) break;
                    out.add(d);
                }
            }
        }
        return out;
    }
}

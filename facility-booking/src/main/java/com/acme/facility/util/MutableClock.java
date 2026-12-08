package com.acme.facility.util;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/** A clock whose time can be moved, so cancellation windows, completion and history can be simulated and tested. */
public final class MutableClock extends Clock {

    private volatile Instant instant;
    private final ZoneId zone;

    public MutableClock(LocalDateTime start, ZoneId zone) {
        this.zone = zone;
        this.instant = start.atZone(zone).toInstant();
    }

    private volatile boolean live;

    public void set(LocalDateTime time) {
        this.live = false;
        this.instant = time.atZone(zone).toInstant();
    }

    /** Switches from simulated time to the real system time (used by the web server after seeding history). */
    public void goLive() { this.live = true; }

    public void advance(Duration d) { this.instant = instant.plus(d); }

    @Override public ZoneId getZone() { return zone; }

    @Override public Clock withZone(ZoneId z) { return new MutableClock(LocalDateTime.ofInstant(instant, z), z); }

    @Override public Instant instant() { return live ? Instant.now() : instant; }
}

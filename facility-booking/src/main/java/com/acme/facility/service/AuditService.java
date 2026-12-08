package com.acme.facility.service;

import com.acme.facility.model.AuditEntry;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/** Append-only audit trail. Entries are never modified or deleted. */
public final class AuditService {

    private final Queue<AuditEntry> log = new ConcurrentLinkedQueue<>();
    private final AtomicLong seq = new AtomicLong();
    private final Clock clock;

    public AuditService(Clock clock) {
        this.clock = clock;
    }

    public AuditEntry record(String actorId, AuditEntry.Action action, String entityType, String entityId, String details) {
        AuditEntry e = new AuditEntry(seq.incrementAndGet(), clock.instant(), actorId, action, entityType, entityId, details);
        log.add(e);
        return e;
    }

    public List<AuditEntry> all() { return new ArrayList<>(log); }

    public int size() { return log.size(); }

    /** Complete history of one booking, approval, facility ... in order. */
    public List<AuditEntry> history(String entityId) {
        return log.stream().filter(e -> entityId.equals(e.entityId())).toList();
    }

    public List<AuditEntry> byActor(String actorId) {
        return log.stream().filter(e -> actorId.equals(e.actorId())).toList();
    }

    public List<AuditEntry> between(Instant from, Instant to) {
        return log.stream().filter(e -> !e.at().isBefore(from) && e.at().isBefore(to)).toList();
    }
}

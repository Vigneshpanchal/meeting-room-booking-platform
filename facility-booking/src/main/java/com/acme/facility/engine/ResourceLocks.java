package com.acme.facility.engine;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Per-resource locks. A booking touches several resources (a room plus equipment), so locks are always
 * acquired in sorted id order: two threads wanting {A,B} and {B,A} can never deadlock.
 * Check-then-commit of a booking runs entirely inside the locks, which makes double booking impossible.
 */
public final class ResourceLocks {

    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    public <T> T withLocks(Collection<String> resourceIds, Supplier<T> action) {
        List<String> ordered = resourceIds.stream().distinct().sorted().toList();
        List<ReentrantLock> held = new ArrayList<>(ordered.size());
        try {
            for (String id : ordered) {
                ReentrantLock lock = locks.computeIfAbsent(id, k -> new ReentrantLock());
                lock.lock();
                held.add(lock);
            }
            return action.get();
        } finally {
            for (int i = held.size() - 1; i >= 0; i--) {
                held.get(i).unlock();
            }
        }
    }

    public void withLocks(Collection<String> resourceIds, Runnable action) {
        withLocks(resourceIds, () -> {
            action.run();
            return null;
        });
    }
}

package com.sujistudy.cache;

import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

public final class InMemoryExpiringCache {
    private final int maxEntries;
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>();

    public InMemoryExpiringCache(int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("缓存容量必须大于 0");
        }
        this.maxEntries = maxEntries;
    }

    public synchronized String get(String key) {
        Entry entry = live(key);
        return entry == null ? null : entry.value;
    }

    public synchronized void set(String key, String value, Duration ttl) {
        if (key == null || value == null) {
            return;
        }
        entries.remove(key);
        if (ttl != null && ttl.isZero()) {
            return;
        }
        entries.put(key, new Entry(value, expiresAt(ttl)));
        evictIfNeeded();
    }

    public synchronized boolean setIfAbsent(String key, String value, Duration ttl) {
        if (key == null || value == null) {
            return false;
        }
        if (live(key) != null) {
            return false;
        }
        entries.put(key, new Entry(value, expiresAt(ttl)));
        evictIfNeeded();
        return true;
    }

    public synchronized boolean release(String key, String expectedValue) {
        Entry entry = live(key);
        if (entry == null || expectedValue == null || !expectedValue.equals(entry.value)) {
            return false;
        }
        entries.remove(key);
        return true;
    }

    public synchronized long increment(String key, Duration ttl) {
        Entry entry = live(key);
        if (entry != null) {
            long next = 1L;
            try {
                next = Long.parseLong(entry.value) + 1;
            } catch (NumberFormatException ignored) {
            }
            entry.value = Long.toString(next);
            entry.count = next;
            return next;
        }
        Entry created = new Entry("1", expiresAt(ttl));
        created.count = 1L;
        entries.put(key, created);
        evictIfNeeded();
        return 1L;
    }

    public synchronized void delete(String key) {
        if (key != null) {
            entries.remove(key);
        }
    }

    public synchronized void clear() {
        entries.clear();
    }

    public synchronized int size() {
        removeExpired(System.nanoTime());
        return entries.size();
    }

    private Entry live(String key) {
        if (key == null) {
            return null;
        }
        Entry entry = entries.get(key);
        if (entry == null) {
            return null;
        }
        if (entry.expiresAtNanos != 0L && System.nanoTime() - entry.expiresAtNanos >= 0L) {
            entries.remove(key);
            return null;
        }
        return entry;
    }

    private static long expiresAt(Duration ttl) {
        if (ttl == null) {
            return 0L;
        }
        long nanos = ttl.toNanos();
        if (nanos <= 0) {
            return System.nanoTime();
        }
        long expires = System.nanoTime() + nanos;
        return expires <= 0 ? Long.MAX_VALUE : expires;
    }

    private void evictIfNeeded() {
        evictIfNeeded(System.nanoTime());
    }

    private void evictIfNeeded(long now) {
        removeExpired(now);
        Iterator<Map.Entry<String, Entry>> iterator = entries.entrySet().iterator();
        while (entries.size() > maxEntries && iterator.hasNext()) {
            iterator.next();
            iterator.remove();
        }
    }

    private void removeExpired(long now) {
        Iterator<Map.Entry<String, Entry>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext()) {
            Entry entry = iterator.next().getValue();
            if (entry.expiresAtNanos != 0L && now - entry.expiresAtNanos >= 0L) {
                iterator.remove();
            }
        }
    }

    private static final class Entry {
        private String value;
        private Long count;
        private final long expiresAtNanos;

        private Entry(String value, long expiresAtNanos) {
            this.value = value;
            this.expiresAtNanos = expiresAtNanos;
        }
    }
}

package com.sujistudy.lock;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

@Component
public class LocalRowLockManager {
    private static final int STRIPE_COUNT = 64;
    private static final long LOCK_TIMEOUT_SECONDS = 10L;
    private static final Object HOLDER_KEY = new Object();
    private static final LocalRowLockManager WITHOUT_LOCKING = new LocalRowLockManager(false);

    private final boolean desktop;
    private final ReentrantLock[] stripes;

    public LocalRowLockManager() {
        this(false);
    }

    @Autowired
    public LocalRowLockManager(Environment environment) {
        this(isDesktopProfile(environment));
    }

    public LocalRowLockManager(boolean desktop) {
        this.desktop = desktop;
        this.stripes = new ReentrantLock[STRIPE_COUNT];
        for (int i = 0; i < STRIPE_COUNT; i++) {
            this.stripes[i] = new ReentrantLock();
        }
    }

    public static LocalRowLockManager withoutLocking() {
        return WITHOUT_LOCKING;
    }

    public static LocalRowLockManager forDesktop() {
        return new LocalRowLockManager(true);
    }

    public static boolean isDesktopProfile(Environment environment) {
        for (String profile : environment.getActiveProfiles()) {
            if ("desktop".equalsIgnoreCase(profile)) {
                return true;
            }
        }
        String active = environment.getProperty("spring.profiles.active");
        if (active == null) {
            return false;
        }
        for (String profile : active.split(",")) {
            if ("desktop".equalsIgnoreCase(profile.strip())) {
                return true;
            }
        }
        return false;
    }

    public boolean supportsSelectForUpdate() {
        return !desktop;
    }

    public boolean isDesktop() {
        return desktop;
    }

    public void lockRow(String table, Object key) {
        if (supportsSelectForUpdate()) {
            return;
        }
        ReentrantLock lock = stripeFor(table, key);
        boolean transactional = TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive();
        if (!transactional) {
            lock.lock();
            lock.unlock();
            return;
        }
        LockHolder holder = holder();
        boolean acquired = false;
        try {
            acquired = lock.tryLock(LOCK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
        if (!acquired) {
            holder.releaseAll();
            throw new IllegalStateException("获取本地行锁超时：" + table + ":" + key);
        }
        holder.record(lock);
    }

    private LockHolder holder() {
        Object existing = TransactionSynchronizationManager.getResource(HOLDER_KEY);
        if (existing instanceof LockHolder holder) {
            return holder;
        }
        LockHolder holder = new LockHolder();
        TransactionSynchronizationManager.bindResource(HOLDER_KEY, holder);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                holder.releaseAll();
                if (TransactionSynchronizationManager.hasResource(HOLDER_KEY)) {
                    TransactionSynchronizationManager.unbindResource(HOLDER_KEY);
                }
            }
        });
        return holder;
    }

    private ReentrantLock stripeFor(String table, Object key) {
        String identity = Objects.toString(table, "") + ":" + Objects.toString(key, "");
        return stripes[Math.floorMod(identity.hashCode(), stripes.length)];
    }

    int stripeCount() {
        return stripes.length;
    }

    private static final class LockHolder {
        private final Map<ReentrantLock, Integer> held = new HashMap<>();

        private void record(ReentrantLock lock) {
            held.merge(lock, 1, Integer::sum);
        }

        private void releaseAll() {
            if (held.isEmpty()) {
                return;
            }
            for (Map.Entry<ReentrantLock, Integer> entry : held.entrySet()) {
                for (int i = 0; i < entry.getValue(); i++) {
                    if (entry.getKey().isHeldByCurrentThread()) {
                        entry.getKey().unlock();
                    }
                }
            }
            held.clear();
        }
    }
}

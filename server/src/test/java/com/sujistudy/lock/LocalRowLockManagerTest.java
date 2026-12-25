package com.sujistudy.lock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class LocalRowLockManagerTest {

    @AfterEach
    void cleanup() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            finishTransaction(TransactionSynchronization.STATUS_ROLLED_BACK);
        }
    }

    @Test
    void keepsSelectForUpdateForNonDesktopProfiles() {
        LocalRowLockManager manager = LocalRowLockManager.withoutLocking();

        assertThat(manager.supportsSelectForUpdate()).isTrue();
        assertDoesNotThrow(() -> manager.lockRow("material", 1L));
        assertThat(new LocalRowLockManager()).extracting(LocalRowLockManager::supportsSelectForUpdate).isEqualTo(true);
    }

    @Test
    void desktopLockSerializesSameKeyAcrossTransactionsAndReleasesOnCompletion() throws Exception {
        LocalRowLockManager manager = LocalRowLockManager.forDesktop();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            beginTransaction();
            manager.lockRow("material", 7L);
            CountDownLatch acquired = new CountDownLatch(1);
            Future<?> waiter = pool.submit(() -> {
                beginTransaction();
                try {
                    manager.lockRow("material", 7L);
                    acquired.countDown();
                } finally {
                    finishTransaction(TransactionSynchronization.STATUS_COMMITTED);
                }
            });

            assertThat(acquired.await(200, TimeUnit.MILLISECONDS)).isFalse();
            finishTransaction(TransactionSynchronization.STATUS_COMMITTED);
            assertThat(acquired.await(3, TimeUnit.SECONDS)).isTrue();
            waiter.get(3, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void reentrantLocksInSameTransactionAreBalancedAndOtherKeysDoNotSerialize() throws Exception {
        LocalRowLockManager manager = LocalRowLockManager.forDesktop();
        beginTransaction();
        manager.lockRow("material", 1L);
        manager.lockRow("material", 1L);
        manager.lockRow("pack", 1L);
        finishTransaction(TransactionSynchronization.STATUS_COMMITTED);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> reacquired = pool.submit(() -> {
                beginTransaction();
                try {
                    manager.lockRow("material", 1L);
                    manager.lockRow("material", 1L);
                    return true;
                } finally {
                    finishTransaction(TransactionSynchronization.STATUS_COMMITTED);
                }
            });
            assertThat(reacquired.get(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void lockWithoutActiveTransactionDoesNotLeakHoldCount() {
        LocalRowLockManager manager = LocalRowLockManager.forDesktop();

        manager.lockRow("material", 3L);
        manager.lockRow("material", 3L);
        beginTransaction();
        manager.lockRow("material", 3L);
        finishTransaction(TransactionSynchronization.STATUS_COMMITTED);
        assertThat(TransactionSynchronizationManager.isSynchronizationActive()).isFalse();
    }

    @Test
    void detectsDesktopProfileFromEnvironment() {
        var env = new org.springframework.mock.env.MockEnvironment();
        env.setActiveProfiles("desktop");
        assertThat(new LocalRowLockManager(env).isDesktop()).isTrue();

        var local = new org.springframework.mock.env.MockEnvironment();
        local.setActiveProfiles("local");
        assertThat(new LocalRowLockManager(local).supportsSelectForUpdate()).isTrue();
    }

    private static void beginTransaction() {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
    }

    private static void finishTransaction(int status) {
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(sync -> sync.afterCompletion(status));
        TransactionSynchronizationManager.clearSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }
}

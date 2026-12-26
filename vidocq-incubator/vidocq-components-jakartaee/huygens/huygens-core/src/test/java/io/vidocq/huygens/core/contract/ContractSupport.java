package io.vidocq.huygens.core.contract;

import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import jakarta.enterprise.concurrent.LastExecution;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedTask;
import jakarta.enterprise.concurrent.ManagedTaskListener;
import jakarta.enterprise.concurrent.Trigger;

import io.vidocq.huygens.core.Huygens;

/**
 * Shared fixtures for the contract tests.
 *
 * <p>Objects under test are created only through the public facade {@link Huygens}; container-side
 * shutdown goes through {@link Huygens#shutdownManagedScheduledExecutorService}.
 * The facade returns a fresh instance per call (maintainer confirmation, 2026-12-26), so each test
 * class owns its executor and shuts it down in {@code @AfterEach}.</p>
 */
final class ContractSupport {

    private ContractSupport() {
    }

    static ManagedScheduledExecutorService newExecutor() {
        return Huygens.defaultManagedScheduledExecutorService();
    }

    static void shutdown(ManagedScheduledExecutorService executor) {
        Huygens.shutdownManagedScheduledExecutorService(executor);
    }

    static void await(CountDownLatch latch, String what) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                fail("timed out waiting for " + what);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("interrupted while waiting for " + what);
        }
    }

    /** Latch-based negative-observation window (no Thread.sleep): waits millis, expecting nothing. */
    static void stillness(long millis) {
        try {
            new CountDownLatch(1).await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("interrupted during negative-observation window");
        }
    }

    /** Waits until the condition holds or the generous deadline expires; fails otherwise. */
    static void awaitTrue(java.util.function.BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("timed out waiting for " + what);
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("interrupted while waiting for " + what);
            }
        }
    }

    /** Listener event kinds, in the order the contract tables define them. */
    enum Event {
        SUBMITTED, STARTING, DONE, ABORTED
    }

    record Invocation(Event event, Future<?> future, ManagedExecutorService executor, Object task,
                      Throwable exception) {
    }

    /**
     * Records every listener invocation in a queue, preserving the invocation order.
     * Tests poll the queue with a generous timeout (latch-style synchronization, no sleeps).
     */
    static class RecordingListener implements ManagedTaskListener {
        final LinkedBlockingQueue<Invocation> invocations = new LinkedBlockingQueue<>();

        @Override
        public void taskSubmitted(Future<?> future, ManagedExecutorService executor, Object task) {
            invocations.add(new Invocation(Event.SUBMITTED, future, executor, task, null));
        }

        @Override
        public void taskStarting(Future<?> future, ManagedExecutorService executor, Object task) {
            invocations.add(new Invocation(Event.STARTING, future, executor, task, null));
        }

        @Override
        public void taskDone(Future<?> future, ManagedExecutorService executor, Object task,
                             Throwable exception) {
            invocations.add(new Invocation(Event.DONE, future, executor, task, exception));
        }

        @Override
        public void taskAborted(Future<?> future, ManagedExecutorService executor, Object task,
                                Throwable exception) {
            invocations.add(new Invocation(Event.ABORTED, future, executor, task, exception));
        }

        Invocation poll(String what) {
            try {
                Invocation invocation = invocations.poll(30, TimeUnit.SECONDS);
                if (invocation == null) {
                    fail("timed out waiting for listener event " + what);
                }
                return invocation;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("interrupted while waiting for listener event " + what);
                return null; // unreachable
            }
        }

        /** Returns null if no event arrives within the window (negative assertions). */
        Invocation pollOrNull(long millis) {
            try {
                return invocations.poll(millis, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("interrupted while polling listener events");
                return null; // unreachable
            }
        }
    }

    /** {@code Runnable} + {@link ManagedTask}: attaches a listener and execution properties (row H). */
    static class ManagedRunnable implements Runnable, ManagedTask {
        private final Runnable delegate;
        private final ManagedTaskListener listener;
        private final Map<String, String> properties;

        ManagedRunnable(Runnable delegate, ManagedTaskListener listener, Map<String, String> properties) {
            this.delegate = delegate;
            this.listener = listener;
            this.properties = properties;
        }

        @Override
        public void run() {
            delegate.run();
        }

        @Override
        public ManagedTaskListener getManagedTaskListener() {
            return listener;
        }

        @Override
        public Map<String, String> getExecutionProperties() {
            return properties;
        }
    }

    /** {@code Callable} + {@link ManagedTask}: attaches a listener and execution properties (row H). */
    static final class ManagedCallable<V> implements Callable<V>, ManagedTask {
        private final Callable<V> delegate;
        private final ManagedTaskListener listener;
        private final Map<String, String> properties;

        ManagedCallable(Callable<V> delegate, ManagedTaskListener listener, Map<String, String> properties) {
            this.delegate = delegate;
            this.listener = listener;
            this.properties = properties;
        }

        @Override
        public V call() throws Exception {
            return delegate.call();
        }

        @Override
        public ManagedTaskListener getManagedTaskListener() {
            return listener;
        }

        @Override
        public Map<String, String> getExecutionProperties() {
            return properties;
        }
    }

    /**
     * One-shot trigger (rows E1/E3/E4/E5): the first {@code getNextRunTime} call returns
     * {@code taskScheduledTime + delayMillis}; every later call returns {@code null}
     * (reading A of row E3, settled by the maintainer: no further execution).
     * Records every call argument for assertions.
     */
    static final class OneShotTrigger implements Trigger {
        final long delayMillis;
        final List<LastExecution> lastExecutions = Collections.synchronizedList(new ArrayList<>());
        final List<Date> taskScheduledTimes = Collections.synchronizedList(new ArrayList<>());
        final List<Date> returnedTimes = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch firstCall = new CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger skipCalls = new java.util.concurrent.atomic.AtomicInteger();
        volatile boolean skip;
        volatile RuntimeException skipFailure;
        volatile CountDownLatch gate;
        private int calls;

        OneShotTrigger(long delayMillis) {
            this.delayMillis = delayMillis;
        }

        @Override
        public Date getNextRunTime(LastExecution lastExecutionInfo, Date taskScheduledTime) {
            int call;
            synchronized (this) {
                calls++;
                call = calls;
                lastExecutions.add(lastExecutionInfo);
                taskScheduledTimes.add(taskScheduledTime);
            }
            firstCall.countDown();
            CountDownLatch g = gate;
            if (g != null) {
                try {
                    g.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            Date result = call == 1 ? new Date(taskScheduledTime.getTime() + delayMillis) : null;
            returnedTimes.add(result);
            return result;
        }

        @Override
        public boolean skipRun(LastExecution lastExecutionInfo, Date scheduledRunTime) {
            skipCalls.incrementAndGet();
            if (skipFailure != null) {
                throw skipFailure;
            }
            return skip;
        }
    }

    /**
     * Fixed-rate trigger (rows E2/E3, K2–K5): returns {@code scheduledStart + periodMillis} per
     * call, {@code null} once {@code maxFires} times have been returned (reading A of row E3).
     * Records every call argument and every returned time for assertions.
     */
    static final class FixedRateTrigger implements Trigger {
        final long periodMillis;
        final int maxFires;
        final List<LastExecution> lastExecutions = Collections.synchronizedList(new ArrayList<>());
        final List<Date> taskScheduledTimes = Collections.synchronizedList(new ArrayList<>());
        final List<Date> returnedTimes = Collections.synchronizedList(new ArrayList<>());
        volatile CountDownLatch gate;
        volatile int gateOnCall = -1;
        private int calls;

        FixedRateTrigger(long periodMillis, int maxFires) {
            this.periodMillis = periodMillis;
            this.maxFires = maxFires;
        }

        @Override
        public Date getNextRunTime(LastExecution lastExecutionInfo, Date taskScheduledTime) {
            int call;
            synchronized (this) {
                calls++;
                call = calls;
            }
            if (call == gateOnCall) {
                CountDownLatch g = gate;
                if (g != null) {
                    try {
                        g.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            synchronized (this) {
                lastExecutions.add(lastExecutionInfo);
                taskScheduledTimes.add(taskScheduledTime);
                Date result;
                if (call > maxFires) {
                    result = null;
                } else if (lastExecutionInfo == null) {
                    result = new Date(taskScheduledTime.getTime() + periodMillis);
                } else {
                    Date base = lastExecutionInfo.getScheduledStart();
                    result = new Date((base != null ? base.getTime() : taskScheduledTime.getTime()) + periodMillis);
                }
                returnedTimes.add(result);
                return result;
            }
        }

        @Override
        public boolean skipRun(LastExecution lastExecutionInfo, Date scheduledRunTime) {
            return false;
        }
    }
}

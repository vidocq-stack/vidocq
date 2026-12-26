package io.vidocq.huygens.core.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedTask;
import jakarta.enterprise.concurrent.ManagedTaskListener;

/**
 * Contract tests for the methods inherited from {@code ManagedExecutorService}
 * (rows B1–B11 of AUDIT.md, in scope per maintainer decision Q1).
 * Citations: API Javadoc jakarta.enterprise.concurrent.ManagedExecutorService (3.1.1).
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CompletionStageTest {

    private ManagedScheduledExecutorService executor;

    @BeforeEach
    void setUp() {
        executor = ContractSupport.newExecutor();
    }

    @AfterEach
    void tearDown() {
        if (executor != null) {
            ContractSupport.shutdown(executor);
        }
    }

    /** Function + ManagedTask fixture for row B11. */
    private static final class ManagedFunction<T, R> implements Function<T, R>, ManagedTask {
        private final Function<T, R> delegate;

        ManagedFunction(Function<T, R> delegate) {
            this.delegate = delegate;
        }

        @Override
        public R apply(T t) {
            return delegate.apply(t);
        }

        @Override
        public ManagedTaskListener getManagedTaskListener() {
            return null;
        }

        @Override
        public Map<String, String> getExecutionProperties() {
            return Map.of();
        }
    }

    @Test
    void completedFutureIsAlreadyCompleted() throws Exception {
        // Row B1 — "Returns a new CompletableFuture that is already completed with the specified
        // value."
        CompletableFuture<String> future = executor.completedFuture("value");
        assertTrue(future.isDone(), "row B1: already completed");
        assertEquals("value", future.get(30, TimeUnit.SECONDS), "row B1: completed with the value");
    }

    @Test
    void completedStageIsAlreadyCompleted() throws Exception {
        // Row B2 — "Returns a new CompletionStage that is already completed with the specified
        // value."
        CompletionStage<String> stage = executor.completedStage("value");
        assertEquals("value", stage.toCompletableFuture().get(30, TimeUnit.SECONDS), "row B2");
    }

    @Test
    void copyOfCompletableFutureCompletesWithTheSource() throws Exception {
        // Row B3 — "Returns a new CompletableFuture that is completed by the completion of the
        // specified stage."
        CompletableFuture<String> source = new CompletableFuture<>();
        CompletableFuture<String> copy = executor.copy(source);
        assertFalse(copy.isDone(), "row B3: the copy is not complete before the source");
        source.complete("value");
        assertEquals("value", copy.get(30, TimeUnit.SECONDS), "row B3: completed by the source");
    }

    @Test
    void copyOfCompletionStageCompletesWithTheSource() throws Exception {
        // Row B4 — "Returns a new CompletionStage that is completed by the completion of the
        // specified stage."
        CompletableFuture<String> source = new CompletableFuture<>();
        CompletionStage<String> copy = executor.copy((CompletionStage<String>) source);
        source.complete("value");
        assertEquals("value", copy.toCompletableFuture().get(30, TimeUnit.SECONDS), "row B4");
    }

    @Test
    void failedFutureIsExceptionallyCompleted() {
        // Row B5 — "Returns a new CompletableFuture that is already exceptionally completed with
        // the specified Throwable."
        IllegalStateException boom = new IllegalStateException("boom");
        CompletableFuture<String> future = executor.failedFuture(boom);
        assertTrue(future.isCompletedExceptionally(), "row B5: exceptionally completed");
        ExecutionException ee = assertThrows(ExecutionException.class, () -> future.get(30, TimeUnit.SECONDS),
                "row B5: get() must throw ExecutionException");
        assertSame(boom, ee.getCause(), "row B5: the cause must be the given Throwable");
    }

    @Test
    void failedStageIsExceptionallyCompleted() {
        // Row B6 — "Returns a new CompletionStage that is already exceptionally completed with the
        // specified Throwable."
        IllegalStateException boom = new IllegalStateException("boom");
        CompletionStage<String> stage = executor.failedStage(boom);
        ExecutionException ee = assertThrows(ExecutionException.class,
                () -> stage.toCompletableFuture().get(30, TimeUnit.SECONDS), "row B6");
        assertSame(boom, ee.getCause(), "row B6: the cause must be the given Throwable");
    }

    @Test
    void newIncompleteFutureIsNotDone() throws Exception {
        // Row B8 — "Returns a new incomplete CompletableFuture."
        CompletableFuture<String> future = executor.newIncompleteFuture();
        assertFalse(future.isDone(), "row B8: incomplete");
        future.complete("value");
        assertEquals("value", future.get(30, TimeUnit.SECONDS), "row B8: completable by the caller");
    }

    @Test
    void runAsyncRunsTheActionOnThisExecutor() throws Exception {
        // Row B9 — "Returns a new CompletableFuture that is completed by a task running in this
        // executor after it runs the given action."
        CountDownLatch ran = new CountDownLatch(1);
        AtomicReference<Thread> actionThread = new AtomicReference<>();
        CompletableFuture<Void> future = executor.runAsync(() -> {
            actionThread.set(Thread.currentThread());
            ran.countDown();
        });
        ContractSupport.await(ran, "runAsync action to run");
        assertNull(future.get(30, TimeUnit.SECONDS), "row B9: CompletableFuture<Void>");
        assertNotSame(Thread.currentThread(), actionThread.get(),
                "row B9: the action must run on an executor thread, not the caller thread");
    }

    @Test
    void supplyAsyncRunsTheSupplierOnThisExecutor() throws Exception {
        // Row B10 — "Returns a new CompletableFuture that is completed by a task running in this
        // executor after it runs the given action."
        AtomicReference<Thread> supplierThread = new AtomicReference<>();
        CompletableFuture<String> future = executor.supplyAsync(() -> {
            supplierThread.set(Thread.currentThread());
            return "supplied";
        });
        assertEquals("supplied", future.get(30, TimeUnit.SECONDS), "row B10: the supplier result");
        assertNotSame(Thread.currentThread(), supplierThread.get(),
                "row B10: the supplier must run on an executor thread");
    }

    @Test
    void dependentStagesUseThisExecutorAsDefaultFacility() throws Exception {
        // Rows B1/B9 class-level — "This executor is the default asynchronous execution facility
        // for the new completion stage that is returned by this method and all dependent stages
        // that are created from it."
        AtomicReference<Thread> dependentThread = new AtomicReference<>();
        CompletableFuture<Integer> stage = executor.completedFuture(1)
                .thenApplyAsync(x -> {
                    dependentThread.set(Thread.currentThread());
                    return x + 1;
                });
        assertEquals(2, stage.get(30, TimeUnit.SECONDS), "row B1: dependent stage result");
        assertNotSame(Thread.currentThread(), dependentThread.get(),
                "row B1: dependent async actions must run on the executor");
    }

    @Test
    void getContextServiceReturnsAContextService() {
        // Row B7 — "Returns a ContextService which has the same propagation settings as this
        // ManagedExecutorService ...". The propagation-settings equality is not observable through
        // the core facade standalone (no container contexts); only existence and basic function
        // are asserted here (see AUDIT.md, row B7 note).
        jakarta.enterprise.concurrent.ContextService contextService = executor.getContextService();
        assertNotNull(contextService, "row B7: getContextService() must not return null");
        assertNotNull(contextService.contextualRunnable(() -> {
        }), "row B7: the returned ContextService must be functional");
    }

    @Test
    void completionStagesRejectManagedTaskActions() {
        // Row B11 — "Completion stages that are backed by a ManagedExecutorService must raise
        // java.lang.IllegalArgumentException if supplied with an action that implements
        // ManagedTask."
        // This assertion covers the reading common to both interpretations of the citation (see
        // AUDIT.md row B11): a dependent stage of a backed stage supplied with a ManagedTask
        // action. Whether the creation methods runAsync/supplyAsync must also raise is
        // interpretation-dependent and is therefore not asserted here (status AMBIGUOUS).
        assertThrows(IllegalArgumentException.class,
                () -> executor.completedFuture(1).thenApplyAsync(new ManagedFunction<>(x -> x + 1)),
                "row B11: dependent stage supplied with a ManagedTask action");
    }
}

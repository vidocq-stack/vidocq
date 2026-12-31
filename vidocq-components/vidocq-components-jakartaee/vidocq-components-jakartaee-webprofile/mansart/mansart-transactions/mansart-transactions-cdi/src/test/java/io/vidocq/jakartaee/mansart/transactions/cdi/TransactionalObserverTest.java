/*
 * Copyright (c) 2026 Yann Blazart, Antoine Sabot-Durand and the Vidocq contributors
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * This Source Code may also be made available under the following Secondary
 * Licenses when the conditions for such availability set forth in the Eclipse
 * Public License, v. 2.0 are satisfied: GNU General Public License, version 2
 * or any later version, which is available at
 * https://www.gnu.org/licenses/old-licenses/gpl-2.0.html
 *
 * It is also made available under the European Union Public Licence v. 1.2,
 * which is available at
 * https://joinup.ec.europa.eu/collection/eupl/eupl-text-eupl-12
 *
 * SPDX-License-Identifier: EPL-2.0 OR EUPL-1.2 OR GPL-2.0-or-later
 */
package io.vidocq.jakartaee.mansart.transactions.cdi;

import io.vidocq.jakartaee.vauban.junit.AddBeans;
import io.vidocq.jakartaee.vauban.junit.VaubanTest;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.context.control.RequestContextController;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Reception;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.Synthesis;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticObserver;
import jakarta.enterprise.inject.spi.EventContext;
import jakarta.inject.Inject;
import jakarta.transaction.RollbackException;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.SystemException;
import jakarta.transaction.TransactionManager;
import jakarta.transaction.TransactionScoped;
import jakarta.transaction.TransactionSynchronizationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.Serializable;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Transactional observer methods in the transactions of Mansart (CDI 4.1 §9.4.5 and §9.5, Vidocq/vidocq#1239): each
 * phase against each outcome, and what the observer finds when it is notified.
 */
@VaubanTest
@AddBeans({
        MansartTransactionsProducer.class,
        MansartTransactionsExtension.class,
        TransactionalObserverTest.Shop.class,
        TransactionalObserverTest.PhaseObservers.class,
        TransactionalObserverTest.FailingObservers.class,
        TransactionalObserverTest.RefusingObserver.class,
        TransactionalObserverTest.NumberObserver.class,
        TransactionalObserverTest.Basket.class,
        TransactionalObserverTest.Visit.class,
        TransactionalObserverTest.ContextObservers.class,
        TransactionalObserverTest.SyntheticObserverExtension.class
})
class TransactionalObserverTest {

    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final String BEFORE_COMPLETION = "BEFORE_COMPLETION";
    private static final String AFTER_COMPLETION = "AFTER_COMPLETION";
    private static final String AFTER_SUCCESS = "AFTER_SUCCESS";
    private static final String AFTER_FAILURE = "AFTER_FAILURE";

    private static final List<String> NOTIFIED = new CopyOnWriteArrayList<>();

    @Inject TransactionManager tm;
    @Inject Shop shop;
    @Inject Basket basket;
    @Inject TransactionSynchronizationRegistry registry;

    public record Ordered(String id) { }

    public record Failing(String id) { }

    public record Refused(String id) { }

    public record Numbered(int number) { }

    public record Seen(String id) { }

    public record Synthetic(String id) { }

    @ApplicationScoped
    public static class Shop {
        @Inject Event<Object> events;
        @Inject RequestContextController request;
        @Inject Visit visit;

        public void fire(Object event) {
            events.fire(event);
        }

        /** Runs {@code work} in a request of its own. */
        public void inRequest(Callable<?> work) throws Exception {
            request.activate();
            try {
                work.call();
            } finally {
                request.deactivate();
            }
        }

        public void visit() {
            visit.touch();
        }
    }

    @ApplicationScoped
    public static class PhaseObservers {
        void inProgress(@Observes Ordered event) {
            NOTIFIED.add(IN_PROGRESS);
        }

        void before(@Observes(during = TransactionPhase.BEFORE_COMPLETION) Ordered event) {
            NOTIFIED.add(BEFORE_COMPLETION);
        }

        void after(@Observes(during = TransactionPhase.AFTER_COMPLETION) @Priority(1) Ordered event) {
            NOTIFIED.add(AFTER_COMPLETION);
        }

        void success(@Observes(during = TransactionPhase.AFTER_SUCCESS) @Priority(2) Ordered event) {
            NOTIFIED.add(AFTER_SUCCESS);
        }

        void failure(@Observes(during = TransactionPhase.AFTER_FAILURE) @Priority(2) Ordered event) {
            NOTIFIED.add(AFTER_FAILURE);
        }
    }

    @ApplicationScoped
    public static class FailingObservers {
        void before(@Observes(during = TransactionPhase.BEFORE_COMPLETION) Failing event) {
            throw new IllegalStateException("expected by the test");
        }

        void success(@Observes(during = TransactionPhase.AFTER_SUCCESS) @Priority(1) Failing event) {
            throw new AssertionError("expected by the test");
        }

        void other(@Observes(during = TransactionPhase.AFTER_SUCCESS) @Priority(2) Failing event) {
            NOTIFIED.add(AFTER_SUCCESS);
        }
    }

    @ApplicationScoped
    public static class RefusingObserver {
        @Inject TransactionManager manager;

        void refuse(@Observes(during = TransactionPhase.BEFORE_COMPLETION) Refused event) throws SystemException {
            manager.setRollbackOnly();
        }

        void failure(@Observes(during = TransactionPhase.AFTER_FAILURE) Refused event) {
            NOTIFIED.add(AFTER_FAILURE);
        }
    }

    @ApplicationScoped
    public static class NumberObserver {
        void success(@Observes(during = TransactionPhase.AFTER_SUCCESS) Numbered event) {
            NOTIFIED.add("success " + event.number());
        }

        void failure(@Observes(during = TransactionPhase.AFTER_FAILURE) Numbered event) {
            NOTIFIED.add("failure " + event.number());
        }
    }

    @TransactionScoped
    public static class Basket implements Serializable {
        private static final long serialVersionUID = 1L;
        private int items;

        public void add() {
            items++;
        }

        public int items() {
            return items;
        }
    }

    @RequestScoped
    public static class Visit {
        private int pages;

        public void touch() {
            pages++;
        }

        void ifExists(@Observes(during = TransactionPhase.AFTER_SUCCESS, notifyObserver = Reception.IF_EXISTS)
                Seen event) {
            NOTIFIED.add("visit " + pages);
        }
    }

    @ApplicationScoped
    public static class ContextObservers {
        @Inject Basket basket;

        void before(@Observes(during = TransactionPhase.BEFORE_COMPLETION) Seen event) {
            NOTIFIED.add("basket " + basket.items());
        }

        void after(@Observes(during = TransactionPhase.AFTER_COMPLETION) @Priority(1) Seen event) {
            try {
                NOTIFIED.add("basket " + basket.items());
            } catch (ContextNotActiveException _) {
                NOTIFIED.add("no basket");
            }
        }
    }

    public static class SyntheticObserverExtension implements BuildCompatibleExtension {
        @Synthesis
        public void synthesize(SyntheticComponents components) {
            components.addObserver(Synthetic.class).transactionPhase(TransactionPhase.AFTER_SUCCESS)
                    .observeWith(SyntheticRecorder.class);
        }
    }

    public static class SyntheticRecorder implements SyntheticObserver<Synthetic> {
        @Override
        public void observe(EventContext<Synthetic> event, Parameters params) {
            NOTIFIED.add("synthetic " + event.getEvent().id());
        }
    }

    @BeforeEach
    void clear() {
        NOTIFIED.clear();
    }

    @AfterEach
    void cleanup() throws Exception {
        tm.setTransactionTimeout(0);
        if (tm.getStatus() != Status.STATUS_NO_TRANSACTION) tm.rollback();
    }

    private static Synchronization failingBeforeCompletion() {
        return new Synchronization() {
            @Override public void beforeCompletion() { throw new IllegalStateException("a flush that fails"); }
            @Override public void afterCompletion(int status) { /* only the failure matters */ }
        };
    }

    private void fireInTheTransaction() {
        shop.fire(new Ordered("1"));
        assertThat(NOTIFIED).containsExactly(IN_PROGRESS);
        NOTIFIED.clear();
    }

    // ============ Each phase against each outcome ============

    @Test
    void aCommitNotifiesBeforeThenAfterCompletionAndSuccess() throws Exception {
        tm.begin();
        fireInTheTransaction();

        tm.commit();

        assertThat(NOTIFIED).containsExactly(BEFORE_COMPLETION, AFTER_COMPLETION, AFTER_SUCCESS);
    }

    @Test
    void aRollbackNotifiesAfterCompletionAndFailure() throws Exception {
        tm.begin();
        fireInTheTransaction();

        tm.rollback();

        assertThat(NOTIFIED).containsExactly(AFTER_COMPLETION, AFTER_FAILURE);
    }

    @Test
    void aCommitOfARollbackOnlyTransactionNotifiesTheFailure() throws Exception {
        tm.begin();
        fireInTheTransaction();
        tm.setRollbackOnly();

        assertThatThrownBy(tm::commit).isInstanceOf(RollbackException.class);

        assertThat(NOTIFIED).containsExactly(AFTER_COMPLETION, AFTER_FAILURE);
    }

    @Test
    void aLaterParticipantThatFailsBeforeCompletionNotifiesTheFailure() throws Exception {
        tm.begin();
        fireInTheTransaction();
        tm.getTransaction().registerSynchronization(failingBeforeCompletion());

        assertThatThrownBy(tm::commit).isInstanceOf(RollbackException.class);

        assertThat(NOTIFIED).containsExactly(BEFORE_COMPLETION, AFTER_COMPLETION, AFTER_FAILURE);
    }

    @Test
    void anEarlierParticipantThatFailsBeforeCompletionSkipsThatPhase() throws Exception {
        tm.begin();
        tm.getTransaction().registerSynchronization(failingBeforeCompletion());
        fireInTheTransaction();

        assertThatThrownBy(tm::commit).isInstanceOf(RollbackException.class);

        assertThat(NOTIFIED).containsExactly(AFTER_COMPLETION, AFTER_FAILURE);
    }

    /** A persistence context flushes, and a connection is given back, in an interposed synchronization. */
    @Test
    void observersRunBeforeTheInterposedSynchronizationsThenAfterThem() throws Exception {
        tm.begin();
        registry.registerInterposedSynchronization(new Synchronization() {
            @Override public void beforeCompletion() { NOTIFIED.add("flush"); }
            @Override public void afterCompletion(int status) { NOTIFIED.add("release"); }
        });
        fireInTheTransaction();

        tm.commit();

        assertThat(NOTIFIED).containsExactly(BEFORE_COMPLETION, "flush", "release", AFTER_COMPLETION, AFTER_SUCCESS);
    }

    // ============ No transaction to wait for ============

    @Test
    void withoutATransactionAllAreNotifiedAtOnce() {
        shop.fire(new Ordered("1"));

        assertThat(NOTIFIED).containsExactly(AFTER_COMPLETION, AFTER_SUCCESS, AFTER_FAILURE, IN_PROGRESS,
                BEFORE_COMPLETION);
    }

    @Test
    void inARollbackOnlyTransactionAllButSuccessAreNotifiedAtOnce() throws Exception {
        tm.begin();
        tm.setRollbackOnly();

        shop.fire(new Ordered("1"));

        assertThat(NOTIFIED).containsExactly(AFTER_COMPLETION, AFTER_FAILURE, IN_PROGRESS, BEFORE_COMPLETION);
        NOTIFIED.clear();
        tm.rollback();
        assertThat(NOTIFIED).isEmpty();
    }

    // ============ Exceptions ============

    @Test
    void whatAnObserverThrowsChangesNeitherTheOutcomeNorTheOthers() throws Exception {
        tm.begin();
        shop.fire(new Failing("1"));

        tm.commit();

        assertThat(NOTIFIED).containsExactly(AFTER_SUCCESS);
        assertThat(tm.getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
    }

    @Test
    void anObserverRollsBackWithSetRollbackOnly() throws Exception {
        tm.begin();
        shop.fire(new Refused("1"));

        assertThatThrownBy(tm::commit).isInstanceOf(RollbackException.class);

        assertThat(NOTIFIED).containsExactly(AFTER_FAILURE);
    }

    // ============ The transaction an event belongs to ============

    @Test
    void anEventFollowsTheTransactionItWasFiredInAcrossSuspendAndResume() throws Exception {
        tm.begin();
        shop.fire(new Numbered(1));
        var outer = tm.suspend();
        tm.begin();
        shop.fire(new Numbered(2));

        tm.commit();
        assertThat(NOTIFIED).containsExactly("success 2");

        tm.resume(outer);
        shop.fire(new Numbered(3));
        tm.rollback();
        assertThat(NOTIFIED).containsExactly("success 2", "failure 1", "failure 3");
    }

    @Test
    void aTransactionThatTimesOutNotifiesTheFailure() throws Exception {
        tm.setTransactionTimeout(1);
        tm.begin();
        shop.fire(new Numbered(1));
        while (tm.getStatus() != Status.STATUS_MARKED_ROLLBACK) {
            LockSupport.parkNanos(20_000_000);
        }

        assertThatThrownBy(tm::commit).isInstanceOf(RollbackException.class);

        assertThat(NOTIFIED).containsExactly("failure 1");
    }

    @Test
    void concurrentTransactionsEachNotifyTheirOwnEventsWithTheirOwnOutcome() throws Exception {
        int count = 400;
        var ready = new CountDownLatch(count);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var running = new ArrayList<Future<Void>>();
            for (int i = 0; i < count; i++) {
                int number = i;
                Callable<Void> transaction = () -> {
                    tm.begin();
                    shop.fire(new Numbered(number));
                    ready.countDown();
                    ready.await();
                    if (number % 2 == 0) {
                        tm.commit();
                    } else {
                        tm.rollback();
                    }
                    return null;
                };
                running.add(threads.submit(transaction));
            }
            for (var transaction : running) {
                transaction.get();
            }
        }

        var expected = new ArrayList<String>();
        for (int i = 0; i < count; i++) {
            expected.add((i % 2 == 0 ? "success " : "failure ") + i);
        }
        assertThat(List.copyOf(NOTIFIED)).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    void nothingHoldsAnEventOnceItsTransactionIsComplete() throws Exception {
        var event = new WeakReference<>(fireAndCommit());

        for (int i = 0; i < 50 && event.get() != null; i++) {
            System.gc();
            LockSupport.parkNanos(10_000_000);
        }

        assertThat(event.get()).isNull();
    }

    private Object fireAndCommit() throws Exception {
        var event = new Numbered(7);
        tm.begin();
        shop.fire(event);
        tm.commit();
        return event;
    }

    // ============ What the observer finds ============

    @Test
    void theTransactionScopeIsActiveBeforeCompletionAndOverAfterIt() throws Exception {
        tm.begin();
        basket.add();
        shop.fire(new Seen("1"));

        tm.commit();

        assertThat(NOTIFIED).containsExactly("basket 1", "no basket");
    }

    @Test
    void aConditionalObserverIsNotifiedWhenItsBeanExistsAtCompletion() throws Exception {
        shop.inRequest(() -> {
            tm.begin();
            shop.fire(new Seen("1"));
            tm.commit();
            assertThat(NOTIFIED).containsExactly("basket 0", "no basket");
            NOTIFIED.clear();

            tm.begin();
            shop.fire(new Seen("2"));
            shop.visit();
            tm.commit();
            assertThat(NOTIFIED).containsExactly("basket 0", "no basket", "visit 1");
            return null;
        });
    }

    @Test
    void aSyntheticObserverWaitsForItsPhase() throws Exception {
        tm.begin();
        shop.fire(new Synthetic("rolled back"));
        tm.rollback();
        tm.begin();
        shop.fire(new Synthetic("committed"));
        assertThat(NOTIFIED).isEmpty();

        tm.commit();

        assertThat(NOTIFIED).containsExactly("synthetic committed");
    }
}

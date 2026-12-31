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
package io.vidocq.jakartaee.vauban.core.event;

import io.vidocq.jakartaee.vauban.api.TransactionNotifier;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Reception;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.enterprise.inject.AmbiguousResolutionException;
import jakarta.enterprise.inject.spi.EventMetadata;
import jakarta.enterprise.util.AnnotationLiteral;
import jakarta.inject.Qualifier;
import jakarta.inject.Singleton;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Transactional observer methods (CDI 4.1 §9.4.5 and §9.5) through the {@link TransactionNotifier} a transaction
 * provider gives, played here by {@link Transactions}, which follows the completion of Jakarta Transactions.
 */
@DisplayName("Transactional observer methods (Vidocq/vidocq#1239)")
class TransactionalObserverTest {

    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final String BEFORE_COMPLETION = "BEFORE_COMPLETION";
    private static final String AFTER_COMPLETION = "AFTER_COMPLETION";
    private static final String AFTER_SUCCESS = "AFTER_SUCCESS";
    private static final String AFTER_FAILURE = "AFTER_FAILURE";

    /** What the observers received, in order. */
    private static final List<String> NOTIFIED = new CopyOnWriteArrayList<>();

    /** A transaction provider: one transaction per thread, completed as Jakarta Transactions does. */
    @Singleton
    public static class Transactions implements TransactionNotifier {

        private static final class Transaction {
            private final List<Listener> listeners = new ArrayList<>();
            private boolean rollbackOnly;
        }

        private final ThreadLocal<Transaction> current = new ThreadLocal<>();

        @Override
        public Registration register(Listener listener) {
            var transaction = current.get();
            if (transaction == null) {
                return Registration.NO_TRANSACTION;
            }
            if (transaction.rollbackOnly) {
                return Registration.REFUSED;
            }
            transaction.listeners.add(listener);
            return Registration.REGISTERED;
        }

        void begin() {
            current.set(new Transaction());
        }

        void setRollbackOnly() {
            current.get().rollbackOnly = true;
        }

        /** Whether the transaction committed. By index: a listener may register another one. */
        boolean commit() {
            var transaction = current.get();
            for (int i = 0; !transaction.rollbackOnly && i < transaction.listeners.size(); i++) {
                transaction.listeners.get(i).beforeCompletion();
            }
            return complete(!transaction.rollbackOnly);
        }

        void rollback() {
            complete(false);
        }

        private boolean complete(boolean committed) {
            var transaction = current.get();
            current.remove();
            transaction.listeners.forEach(listener -> listener.afterCompletion(committed));
            return committed;
        }

        Object suspend() {
            var transaction = current.get();
            current.remove();
            return transaction;
        }

        void resume(Object suspended) {
            current.set((Transaction) suspended);
        }
    }

    @Singleton
    public static class OtherTransactions implements TransactionNotifier {
        @Override
        public Registration register(Listener listener) {
            return Registration.NO_TRANSACTION;
        }
    }

    public record Ordered(String id) { }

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

    private VaubanContainer container;
    private Transactions transactions;

    @BeforeEach
    void clear() {
        NOTIFIED.clear();
    }

    @AfterEach
    void close() {
        if (container != null) {
            container.close();
        }
    }

    private void start(Class<?>... beans) {
        var builder = VaubanContainer.builder().addBeanClass(Transactions.class);
        for (var bean : beans) {
            builder.addBeanClass(bean);
        }
        container = builder.build();
        transactions = container.select(Transactions.class);
    }

    private void fire(Object event) {
        container.getBeanManager().getEvent().select(Object.class).fire(event);
    }

    private static void assertNotified(String... expected) {
        assertEquals(List.of(expected), List.copyOf(NOTIFIED));
    }

    @Nested
    @DisplayName("Each phase against each outcome")
    class PhasesAndOutcomes {

        @BeforeEach
        void started() {
            start(PhaseObservers.class);
            transactions.begin();
        }

        private void fireInTheTransaction() {
            fire(new Ordered("1"));
            assertNotified(IN_PROGRESS);
            NOTIFIED.clear();
        }

        @Test
        @DisplayName("a commit notifies BEFORE_COMPLETION, then AFTER_COMPLETION and AFTER_SUCCESS")
        void commit() {
            fireInTheTransaction();

            assertTrue(transactions.commit());

            assertNotified(BEFORE_COMPLETION, AFTER_COMPLETION, AFTER_SUCCESS);
        }

        @Test
        @DisplayName("a rollback notifies AFTER_COMPLETION and AFTER_FAILURE")
        void rollback() {
            fireInTheTransaction();

            transactions.rollback();

            assertNotified(AFTER_COMPLETION, AFTER_FAILURE);
        }

        @Test
        @DisplayName("a transaction marked rollback-only after the event notifies AFTER_COMPLETION and AFTER_FAILURE")
        void rollbackOnlyThenCommit() {
            fireInTheTransaction();
            transactions.setRollbackOnly();

            transactions.commit();

            assertNotified(AFTER_COMPLETION, AFTER_FAILURE);
        }

        @Test
        @DisplayName("a participant that turns the commit into a rollback gives AFTER_FAILURE")
        void anotherParticipantRollsBack() {
            fireInTheTransaction();
            transactions.register(new TransactionNotifier.Listener() {
                @Override
                public void beforeCompletion() {
                    transactions.setRollbackOnly();
                }

                @Override
                public void afterCompletion(boolean committed) {
                    // only the mark matters
                }
            });

            transactions.commit();

            assertNotified(BEFORE_COMPLETION, AFTER_COMPLETION, AFTER_FAILURE);
        }
    }

    @Nested
    @DisplayName("No transaction to wait for")
    class NoTransactionToWaitFor {

        @Test
        @DisplayName("without a transaction, transactional observers are notified at once, by priority")
        void noTransaction() {
            start(PhaseObservers.class);

            fire(new Ordered("1"));

            assertNotified(AFTER_COMPLETION, AFTER_SUCCESS, AFTER_FAILURE, IN_PROGRESS, BEFORE_COMPLETION);
        }

        @Test
        @DisplayName("without a transaction provider, transactional observers are notified at once")
        void noProvider() {
            container = VaubanContainer.builder().addBeanClass(PhaseObservers.class).build();

            fire(new Ordered("1"));

            assertEquals(5, NOTIFIED.size());
        }

        @Test
        @DisplayName("two transaction providers are ambiguous, and an event with no transactional observer needs neither")
        void twoProviders() {
            start(PhaseObservers.class, OtherTransactions.class, PlainObserver.class);
            var transactional = new Ordered("1");

            fire(new Numbered(1));
            assertNotified("plain");
            assertThrows(AmbiguousResolutionException.class, () -> fire(transactional));
        }

        @Test
        @DisplayName("in a transaction already marked rollback-only, all are notified at once but AFTER_SUCCESS")
        void alreadyRollbackOnly() {
            start(PhaseObservers.class);
            transactions.begin();
            transactions.setRollbackOnly();

            fire(new Ordered("1"));

            assertNotified(AFTER_COMPLETION, AFTER_FAILURE, IN_PROGRESS, BEFORE_COMPLETION);
            NOTIFIED.clear();
            transactions.rollback();
            assertNotified();
        }
    }

    public record Numbered(int number) { }

    @ApplicationScoped
    public static class PlainObserver {
        void on(@Observes Numbered event) {
            NOTIFIED.add("plain");
        }
    }

    @ApplicationScoped
    public static class PriorityObservers {
        void last(@Observes(during = TransactionPhase.AFTER_SUCCESS) @Priority(30) Numbered event) {
            NOTIFIED.add(event.number() + " last");
        }

        void first(@Observes(during = TransactionPhase.AFTER_SUCCESS) @Priority(10) Numbered event) {
            NOTIFIED.add(event.number() + " first");
        }
    }

    @ApplicationScoped
    public static class NestingObservers {
        private final VaubanContainer owner = VaubanContainer.current();

        void nest(@Observes Ordered event) {
            owner.getBeanManager().getEvent().select(Numbered.class).fire(new Numbered(0));
        }

        void success(@Observes(during = TransactionPhase.AFTER_SUCCESS) Ordered event) {
            NOTIFIED.add("outer");
        }
    }

    public static class Basket {
        private String content = "as fired";
    }

    @ApplicationScoped
    public static class BasketObserver {
        private static Object received;

        void success(@Observes(during = TransactionPhase.AFTER_SUCCESS) Basket event) {
            received = event;
            NOTIFIED.add(event.content);
        }
    }

    @Nested
    @DisplayName("Order and payload")
    class OrderAndPayload {

        @Test
        @DisplayName("events are notified in the order they were fired, and by priority within one event")
        void fireOrderThenPriority() {
            start(PriorityObservers.class);
            transactions.begin();
            fire(new Numbered(1));
            fire(new Numbered(2));

            transactions.commit();

            assertNotified("1 first", "1 last", "2 first", "2 last");
        }

        @Test
        @DisplayName("an event fired by an observer of another one comes after it")
        void nestedEventComesAfter() {
            start(PriorityObservers.class, NestingObservers.class);
            transactions.begin();
            fire(new Ordered("outer"));

            transactions.commit();

            assertNotified("outer", "0 first", "0 last");
        }

        @Test
        @DisplayName("the observer receives the very object that was fired, not a copy of it")
        void sameObject() {
            start(BasketObserver.class);
            var basket = new Basket();
            transactions.begin();
            fire(basket);
            basket.content = "changed since";

            transactions.commit();

            assertSame(basket, BasketObserver.received);
            assertNotified("changed since");
        }
    }

    public record Failing(String id) { }

    @ApplicationScoped
    public static class FailingBefore {
        void fail(@Observes(during = TransactionPhase.BEFORE_COMPLETION) @Priority(1) Failing event) {
            NOTIFIED.add("fails");
            throw new IllegalStateException("expected by the test");
        }

        void other(@Observes(during = TransactionPhase.BEFORE_COMPLETION) @Priority(2) Failing event) {
            NOTIFIED.add("other");
        }

        void success(@Observes(during = TransactionPhase.AFTER_SUCCESS) Failing event) {
            NOTIFIED.add(AFTER_SUCCESS);
        }
    }

    @ApplicationScoped
    public static class FailingAfter {
        void error(@Observes(during = TransactionPhase.AFTER_SUCCESS) @Priority(1) Failing event) {
            NOTIFIED.add("error");
            throw new AssertionError("expected by the test");
        }

        void checked(@Observes(during = TransactionPhase.AFTER_SUCCESS) @Priority(2) Failing event) throws Exception {
            NOTIFIED.add("checked");
            throw new java.io.IOException("expected by the test");
        }

        void other(@Observes(during = TransactionPhase.AFTER_SUCCESS) @Priority(3) Failing event) {
            NOTIFIED.add("other");
        }
    }

    @ApplicationScoped
    public static class FailingAtOnce {
        void success(@Observes(during = TransactionPhase.AFTER_COMPLETION) @Priority(1) Failing event) {
            NOTIFIED.add(AFTER_COMPLETION);
        }

        void fail(@Observes @Priority(2) Failing event) {
            throw new IllegalStateException("aborts the event");
        }
    }

    @ApplicationScoped
    public static class Marking {
        private final Transactions provider = VaubanContainer.current().select(Transactions.class);

        void refuse(@Observes(during = TransactionPhase.BEFORE_COMPLETION) Failing event) {
            provider.setRollbackOnly();
        }

        void failure(@Observes(during = TransactionPhase.AFTER_FAILURE) Failing event) {
            NOTIFIED.add(AFTER_FAILURE);
        }
    }

    @Nested
    @DisplayName("Exceptions")
    class Exceptions {

        @Test
        @DisplayName("one thrown before completion is caught: the others are notified and the transaction commits")
        void beforeCompletion() {
            start(FailingBefore.class);
            transactions.begin();
            fire(new Failing("1"));

            assertTrue(transactions.commit());

            assertNotified("fails", "other", AFTER_SUCCESS);
        }

        @Test
        @DisplayName("one thrown after completion, an Error included, is caught: the others are notified")
        void afterCompletion() {
            start(FailingAfter.class);
            transactions.begin();
            fire(new Failing("1"));

            assertTrue(transactions.commit());

            assertNotified("error", "checked", "other");
        }

        @Test
        @DisplayName("setRollbackOnly() before completion is how an observer rolls the transaction back")
        void setRollbackOnly() {
            start(Marking.class);
            transactions.begin();
            fire(new Failing("1"));

            transactions.commit();

            assertNotified(AFTER_FAILURE);
        }

        @Test
        @DisplayName("one thrown by an IN_PROGRESS observer reaches fire(), and no other observer of the event is called")
        void inProgress() {
            start(FailingAtOnce.class);
            transactions.begin();
            var event = new Failing("1");

            var thrown = assertThrows(IllegalStateException.class, () -> fire(event));

            assertEquals("aborts the event", thrown.getMessage());
            transactions.commit();
            assertNotified();
        }

        @Test
        @DisplayName("without a transaction, one thrown by a transactional observer reaches fire()")
        void withoutATransaction() {
            start(FailingBefore.class);
            var event = new Failing("1");

            assertThrows(IllegalStateException.class, () -> fire(event));

            assertNotified("fails");
        }
    }

    @Qualifier
    @Retention(RetentionPolicy.RUNTIME)
    public @interface Urgent {
        final class Literal extends AnnotationLiteral<Urgent> implements Urgent {
            private static final long serialVersionUID = 1L;
        }
    }

    @ApplicationScoped
    public static class MetadataObserver {
        void success(@Observes(during = TransactionPhase.AFTER_SUCCESS) @Urgent Ordered event, EventMetadata metadata) {
            NOTIFIED.add(((Class<?>) metadata.getType()).getSimpleName() + " " + metadata.getQualifiers().stream()
                    .map(qualifier -> qualifier.annotationType().getSimpleName()).sorted().toList());
        }
    }

    @RequestScoped
    public static class RequestObserver {
        private int seen;

        public void touch() {
            seen++;
        }

        void ifExists(@Observes(during = TransactionPhase.AFTER_SUCCESS, notifyObserver = Reception.IF_EXISTS)
                Ordered event) {
            NOTIFIED.add("seen " + seen);
        }
    }

    @Nested
    @DisplayName("What the observer sees when it is notified")
    class ContextOfTheNotification {

        @Test
        @DisplayName("the EventMetadata is the one of the event as it was fired")
        void metadata() {
            start(MetadataObserver.class);
            transactions.begin();
            container.getBeanManager().getEvent().select(Ordered.class, new Urgent.Literal()).fire(new Ordered("1"));

            transactions.commit();

            assertNotified("Ordered [Any, Default, Urgent]");
        }

        @Test
        @DisplayName("a conditional observer is notified when its bean exists at completion, not when the event is fired")
        void conditionalObserver() {
            start(RequestObserver.class);
            container.requestContext().runInScope(() -> {
                transactions.begin();
                fire(new Ordered("1"));
                transactions.commit();
                assertNotified();

                transactions.begin();
                fire(new Ordered("2"));
                container.select(RequestObserver.class).touch();
                transactions.commit();
                assertNotified("seen 1");
            });
        }

        @Test
        @DisplayName("a conditional observer whose scope is not active is not notified")
        void conditionalObserverOutsideItsScope() {
            start(RequestObserver.class);

            fire(new Ordered("1"));

            assertNotified();
        }
    }

    @Nested
    @DisplayName("The transaction an event belongs to")
    class OwnTransaction {

        @Test
        @DisplayName("an event fired in a nested transaction follows that one, not the suspended one")
        void suspendedTransaction() {
            start(PriorityObservers.class);
            transactions.begin();
            fire(new Numbered(1));
            var outer = transactions.suspend();
            transactions.begin();
            fire(new Numbered(2));

            transactions.commit();
            assertNotified("2 first", "2 last");

            transactions.resume(outer);
            transactions.rollback();
            assertNotified("2 first", "2 last");
        }

        @Test
        @DisplayName("concurrent transactions each notify their own events, with their own outcome")
        void concurrentTransactions() throws Exception {
            start(PriorityObservers.class);
            int count = 400;
            var ready = new CountDownLatch(count);
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                var running = new ArrayList<Future<Boolean>>();
                for (int i = 0; i < count; i++) {
                    int number = i;
                    Callable<Boolean> transaction = () -> {
                        transactions.begin();
                        fire(new Numbered(number));
                        ready.countDown();
                        ready.await();
                        if (number % 2 == 0) {
                            return transactions.commit();
                        }
                        transactions.rollback();
                        return false;
                    };
                    running.add(threads.submit(transaction));
                }
                for (int i = 0; i < count; i++) {
                    assertEquals(i % 2 == 0, running.get(i).get());
                }
            }

            var expected = new ArrayList<String>();
            for (int i = 0; i < count; i += 2) {
                expected.add(i + " first");
                expected.add(i + " last");
            }
            expected.sort(null);
            var notified = new ArrayList<>(NOTIFIED);
            notified.sort(null);
            assertEquals(expected, notified);
        }
    }
}

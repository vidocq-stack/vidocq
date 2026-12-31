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
package io.vidocq.jakartaee.vauban.core.container;

import io.vidocq.jakartaee.vauban.api.InstanceOverrides;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.BeforeDestroyed;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.context.control.RequestContextController;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Shutdown;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.Synthesis;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.inject.Inject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Instance overrides - a test puts an instance behind the client proxies of a bean")
class InstanceOverridesTest {

    @ApplicationScoped
    public static class Clock {
        public long now() {
            return 42L;
        }
    }

    public static class StoppedClock extends Clock {
        @Override
        public long now() {
            return 7L;
        }
    }

    @ApplicationScoped
    public static class ClockReader {
        @Inject
        Clock clock;

        public long read() {
            return clock.now();
        }
    }

    public interface Greeter {
        String greet(String name);
    }

    @ApplicationScoped
    public static class GreeterBean implements Greeter {
        @Override
        public String greet(String name) {
            return "real " + name;
        }
    }

    /** A final bean class: its client proxy extends the nearest class above it. */
    @ApplicationScoped
    public static final class FinalGreeter implements Greeter {
        @Override
        public String greet(String name) {
            return "final " + name;
        }
    }

    @RequestScoped
    public static class Visit {
        public String who() {
            return "real visitor";
        }
    }

    public static class FakeVisit extends Visit {
        @Override
        public String who() {
            return "fake visitor";
        }
    }

    @Dependent
    public static class Tool {
    }

    @Dependent
    public static class Producers {
        @Produces
        @ApplicationScoped
        Supplier<String> words() {
            return () -> "real words";
        }
    }

    /** A synthetic bean: no bean defining annotation, {@link GadgetBce} makes it one. */
    public static class Gadget {
        public String name() {
            return "real gadget";
        }
    }

    public static class FakeGadget extends Gadget {
        @Override
        public String name() {
            return "fake gadget";
        }
    }

    public static class GadgetCreator implements SyntheticBeanCreator<Gadget> {
        @Override
        public Gadget create(Instance<Object> lookup, Parameters params) {
            return new Gadget();
        }
    }

    public static class GadgetBce implements BuildCompatibleExtension {
        @Synthesis
        public void synthesize(SyntheticComponents components) {
            components.addBean(Gadget.class).type(Gadget.class).scope(ApplicationScoped.class)
                    .createWith(GadgetCreator.class);
        }
    }

    /** Reads the clock from the shutdown observers, after a test left an override open. */
    @ApplicationScoped
    public static class ShutdownWitness {
        static final List<String> SEEN = new CopyOnWriteArrayList<>();

        @Inject
        Clock clock;

        void onShutdown(@Observes Shutdown shutdown) {
            SEEN.add("Shutdown " + clock.now());
        }

        void beforeDestroyed(@Observes @BeforeDestroyed(ApplicationScoped.class) Object event) {
            SEEN.add("BeforeDestroyed " + clock.now());
        }
    }

    @Test
    void theBeanManagerOffersOverrides() {
        try (var container = start(false)) {
            assertInstanceOf(InstanceOverrides.class, container.getBeanManager());
        }
    }

    @Test
    void overridesAreOffByDefault() {
        try (var container = VaubanContainer.builder().addBeanClass(Clock.class).build()) {
            InstanceOverrides overrides = overrides(container.getBeanManager());
            Bean<?> clock = bean(container.getBeanManager(), Clock.class);
            StoppedClock stopped = new StoppedClock();

            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> overrides.override(clock, stopped));

            assertTrue(failure.getMessage().contains("instanceOverrides"), failure.getMessage());
        }
    }

    @Test
    void theInitializerPropertyTurnsThemOn() {
        try (var se = new VaubanSeContainerInitializer().disableDiscovery().addBeanClasses(Clock.class)
                .addProperty(VaubanSeContainerInitializer.INSTANCE_OVERRIDES, true).initialize()) {
            BeanManager beanManager = se.getBeanManager();

            assertDoesNotThrow(() -> overrides(beanManager).override(bean(beanManager, Clock.class), new StoppedClock())
                    .close());
        }
    }

    @Test
    void anApplicationScopedOverrideIsSeenThroughAnInjectedProxy() {
        try (var container = start(true, ClockReader.class)) {
            BeanManager beanManager = container.getBeanManager();
            ClockReader reader = reference(beanManager, ClockReader.class);

            var handle = overrides(beanManager).override(bean(beanManager, Clock.class), new StoppedClock());
            assertEquals(7L, reader.read());

            handle.close();
            assertEquals(42L, reader.read());
        }
    }

    @Test
    void theOverridableTypesOfASubclassProxyStartWithTheProxiedClass() {
        try (var container = start(true, GreeterBean.class)) {
            BeanManager beanManager = container.getBeanManager();

            assertEquals(GreeterBean.class,
                    overrides(beanManager).overridableTypes(bean(beanManager, Greeter.class)).getFirst());
        }
    }

    @Test
    void aFinalBeanClassIsOverriddenThroughTheClassAboveIt() {
        try (var container = start(true, FinalGreeter.class)) {
            BeanManager beanManager = container.getBeanManager();
            Bean<?> greeter = bean(beanManager, Greeter.class);
            Greeter proxy = (Greeter) beanManager.getReference(greeter, Greeter.class,
                    beanManager.createCreationalContext(greeter));

            assertEquals(List.of(Object.class, Greeter.class), overrides(beanManager).overridableTypes(greeter));
            try (var _ = overrides(beanManager).override(greeter, (Greeter) name -> "fake " + name)) {
                assertEquals("fake you", proxy.greet("you"));
            }
            assertEquals("final you", proxy.greet("you"));
        }
    }

    @Test
    void theOverridableTypesOfAProducedInterfaceAreItsInterfaces() {
        try (var container = start(true, Producers.class)) {
            BeanManager beanManager = container.getBeanManager();
            var types = overrides(beanManager).overridableTypes(bean(beanManager, WORDS));

            assertEquals(Object.class, types.getFirst());
            assertTrue(types.contains(Supplier.class), types.toString());
        }
    }

    @Test
    void aProducedInterfaceCanBeOverridden() {
        try (var container = start(true, Producers.class)) {
            BeanManager beanManager = container.getBeanManager();
            @SuppressWarnings("unchecked")
            Supplier<String> words = (Supplier<String>) beanManager.getReference(bean(beanManager, WORDS), WORDS,
                    beanManager.createCreationalContext(null));
            Supplier<String> fake = () -> "fake words";

            try (var _ = overrides(beanManager).override(bean(beanManager, WORDS), fake)) {
                assertEquals("fake words", words.get());
            }
            assertEquals("real words", words.get());
        }
    }

    @Test
    void aSyntheticBeanCanBeOverridden() {
        try (var container = start(true, Gadget.class, GadgetCreator.class, GadgetBce.class)) {
            BeanManager beanManager = container.getBeanManager();
            Gadget gadget = reference(beanManager, Gadget.class);

            try (var _ = overrides(beanManager).override(bean(beanManager, Gadget.class), new FakeGadget())) {
                assertEquals("fake gadget", gadget.name());
            }
            assertEquals("real gadget", gadget.name());
        }
    }

    @Test
    void aRequestScopedOverrideNeedsAnActiveRequest() {
        try (var container = start(true, Visit.class)) {
            BeanManager beanManager = container.getBeanManager();
            Visit visit = reference(beanManager, Visit.class);
            RequestContextController request = beanManager.createInstance().select(RequestContextController.class)
                    .get();

            try (var _ = overrides(beanManager).override(bean(beanManager, Visit.class), new FakeVisit())) {
                request.activate();
                try {
                    assertEquals("fake visitor", visit.who());
                } finally {
                    request.deactivate();
                }
                assertThrows(ContextNotActiveException.class, visit::who);
            }
        }
    }

    @Test
    void anOverrideIsSeenFromAnotherThread() throws InterruptedException {
        try (var container = start(true, ClockReader.class)) {
            BeanManager beanManager = container.getBeanManager();
            ClockReader reader = reference(beanManager, ClockReader.class);
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch overridden = new CountDownLatch(1);
            AtomicLong seen = new AtomicLong();
            Thread request = Thread.ofVirtual().start(() -> {
                started.countDown();
                try {
                    overridden.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    return;
                }
                seen.set(reader.read());
            });
            started.await();

            try (var _ = overrides(beanManager).override(bean(beanManager, Clock.class), new StoppedClock())) {
                overridden.countDown();
                request.join();
            }
            assertEquals(7L, seen.get());
        }
    }

    @Test
    void aPseudoScopedBeanIsRefused() {
        try (var container = start(true, Tool.class)) {
            BeanManager beanManager = container.getBeanManager();

            InstanceOverrides overrides = overrides(beanManager);
            Bean<?> tool = bean(beanManager, Tool.class);
            Tool instance = new Tool();

            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> overrides.override(tool, instance));
            assertTrue(failure.getMessage().contains("Dependent"), failure.getMessage());
        }
    }

    @Test
    void theInitializerPropertyIgnoresCase() {
        try (var se = new VaubanSeContainerInitializer().disableDiscovery().addBeanClasses(Clock.class)
                .addProperty(VaubanSeContainerInitializer.INSTANCE_OVERRIDES, "TRUE").initialize()) {
            BeanManager beanManager = se.getBeanManager();

            assertDoesNotThrow(() -> overrides(beanManager).override(bean(beanManager, Clock.class), new StoppedClock())
                    .close());
        }
    }

    @Test
    void anInitializerPropertyThatIsNoBooleanIsRefused() {
        var initializer = new VaubanSeContainerInitializer().disableDiscovery().addBeanClasses(Clock.class)
                .addProperty(VaubanSeContainerInitializer.INSTANCE_OVERRIDES, "yes");

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, initializer::initialize);

        assertTrue(failure.getMessage().contains(VaubanSeContainerInitializer.INSTANCE_OVERRIDES)
                && failure.getMessage().contains("yes"), failure.getMessage());
    }

    @Test
    void aNullInstanceIsRefusedWithItsBean() {
        try (var container = start(true)) {
            BeanManager beanManager = container.getBeanManager();
            InstanceOverrides overrides = overrides(beanManager);
            Bean<?> clock = bean(beanManager, Clock.class);

            NullPointerException failure = assertThrows(NullPointerException.class,
                    () -> overrides.override(clock, null));

            assertTrue(failure.getMessage() != null && failure.getMessage().contains(Clock.class.getName()),
                    String.valueOf(failure.getMessage()));
        }
    }

    @Test
    void aClosedContainerRefusesAnOverride() {
        var container = start(true);
        BeanManager beanManager = container.getBeanManager();
        InstanceOverrides overrides = overrides(beanManager);
        Bean<?> clock = bean(beanManager, Clock.class);
        StoppedClock stopped = new StoppedClock();
        container.close();

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> overrides.override(clock, stopped));

        assertTrue(failure.getMessage().contains("closed"), failure.getMessage());
    }

    @Test
    void theShutdownObserversStillSeeAnOverrideLeftOpen() {
        ShutdownWitness.SEEN.clear();
        try (var container = start(true, ShutdownWitness.class)) {
            BeanManager beanManager = container.getBeanManager();
            overrides(beanManager).override(bean(beanManager, Clock.class), new StoppedClock());
        }

        List<String> seen = List.copyOf(ShutdownWitness.SEEN);
        assertEquals(List.of("Shutdown 7", "BeforeDestroyed 7"), seen);
    }

    @Test
    void aThreadThatCalledBeforeTheOverrideSeesItOnItsNextCall() throws InterruptedException {
        try (var container = start(true, ClockReader.class)) {
            BeanManager beanManager = container.getBeanManager();
            ClockReader reader = reference(beanManager, ClockReader.class);
            CountDownLatch calledOnce = new CountDownLatch(1);
            CountDownLatch overridden = new CountDownLatch(1);
            AtomicLong before = new AtomicLong();
            AtomicLong after = new AtomicLong();
            Thread request = Thread.ofVirtual().start(() -> {
                before.set(reader.read());
                calledOnce.countDown();
                try {
                    overridden.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    return;
                }
                after.set(reader.read());
            });
            calledOnce.await();

            try (var _ = overrides(beanManager).override(bean(beanManager, Clock.class), new StoppedClock())) {
                overridden.countDown();
                request.join();
            }
            assertEquals(42L, before.get());
            assertEquals(7L, after.get());
        }
    }

    @Test
    void aRequestActiveOnAnotherThreadSeesTheOverride() throws InterruptedException {
        try (var container = start(true, Visit.class)) {
            BeanManager beanManager = container.getBeanManager();
            Visit visit = reference(beanManager, Visit.class);
            RequestContextController request = beanManager.createInstance().select(RequestContextController.class)
                    .get();
            CountDownLatch active = new CountDownLatch(1);
            CountDownLatch overridden = new CountDownLatch(1);
            AtomicReference<String> before = new AtomicReference<>();
            AtomicReference<String> after = new AtomicReference<>();
            Thread worker = Thread.ofVirtual().start(() -> {
                request.activate();
                try {
                    before.set(visit.who());
                    active.countDown();
                    overridden.await();
                    after.set(visit.who());
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                } finally {
                    request.deactivate();
                }
            });
            active.await();

            try (var _ = overrides(beanManager).override(bean(beanManager, Visit.class), new FakeVisit())) {
                overridden.countDown();
                worker.join();
            }
            assertEquals("real visitor", before.get());
            assertEquals("fake visitor", after.get());
        }
    }

    @Test
    void anInstanceOfTheWrongTypeIsRefused() {
        try (var container = start(true)) {
            BeanManager beanManager = container.getBeanManager();

            InstanceOverrides overrides = overrides(beanManager);
            Bean<?> clock = bean(beanManager, Clock.class);

            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> overrides.override(clock, "text"));
            assertTrue(failure.getMessage().contains(Clock.class.getName()), failure.getMessage());
        }
    }

    @Test
    void aSecondOverrideIsRefused() {
        try (var container = start(true)) {
            BeanManager beanManager = container.getBeanManager();
            Bean<?> clock = bean(beanManager, Clock.class);
            InstanceOverrides overrides = overrides(beanManager);
            var first = overrides.override(clock, new StoppedClock());
            StoppedClock second = new StoppedClock();

            assertThrows(IllegalStateException.class, () -> overrides.override(clock, second));

            first.close();
            assertDoesNotThrow(() -> overrides(beanManager).override(clock, new StoppedClock()).close());
        }
    }

    @Test
    void closingTwiceDoesNothing() {
        try (var container = start(true, ClockReader.class)) {
            BeanManager beanManager = container.getBeanManager();
            Bean<?> clock = bean(beanManager, Clock.class);
            var first = overrides(beanManager).override(clock, new StoppedClock());
            first.close();
            StoppedClock second = new StoppedClock();

            try (var _ = overrides(beanManager).override(clock, second)) {
                first.close();
                assertEquals(7L, reference(beanManager, ClockReader.class).read());
            }
        }
    }

    @Test
    void closingAHandleAgainLeavesALaterOverrideOfTheSameInstance() {
        try (var container = start(true, ClockReader.class)) {
            BeanManager beanManager = container.getBeanManager();
            Bean<?> clock = bean(beanManager, Clock.class);
            StoppedClock fake = new StoppedClock();
            var first = overrides(beanManager).override(clock, fake);
            first.close();

            try (var _ = overrides(beanManager).override(clock, fake)) {
                first.close();
                assertEquals(7L, reference(beanManager, ClockReader.class).read());
            }
        }
    }

    @Test
    void aNewContainerStartsWithoutOverrides() {
        try (var container = start(true, ClockReader.class)) {
            BeanManager beanManager = container.getBeanManager();
            overrides(beanManager).override(bean(beanManager, Clock.class), new StoppedClock());
        }
        try (var container = start(true, ClockReader.class)) {
            assertEquals(42L, reference(container.getBeanManager(), ClockReader.class).read());
        }
    }

    @Test
    void aBeanOfAnotherContainerIsRefused() {
        try (var first = start(true); var second = start(true)) {
            Bean<?> foreign = bean(first.getBeanManager(), Clock.class);

            InstanceOverrides overrides = overrides(second.getBeanManager());
            StoppedClock stopped = new StoppedClock();

            assertThrows(IllegalArgumentException.class, () -> overrides.override(foreign, stopped));
        }
    }

    static VaubanContainer start(boolean overrides, Class<?>... beans) {
        var builder = VaubanContainer.builder().addBeanClass(Clock.class).instanceOverrides(overrides);
        for (Class<?> bean : beans) {
            builder.addBeanClass(bean);
        }
        return builder.build();
    }

    static InstanceOverrides overrides(BeanManager beanManager) {
        return (InstanceOverrides) beanManager;
    }

    private static final java.lang.reflect.Type WORDS = new jakarta.enterprise.util.TypeLiteral<Supplier<String>>() {
    }.getType();

    static Bean<?> bean(BeanManager beanManager, java.lang.reflect.Type type) {
        return beanManager.resolve(beanManager.getBeans(type));
    }

    static <T> T reference(BeanManager beanManager, Class<T> type) {
        Bean<?> bean = bean(beanManager, type);
        return type.cast(beanManager.getReference(bean, type, beanManager.createCreationalContext(bean)));
    }
}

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
package io.vidocq.microprofile.ravel.internal;

import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.spi.ConfigSource;
import org.eclipse.microprofile.config.spi.Converter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

/**
 * MicroProfile Config 3.1: a {@code ConfigSource} or a {@code Converter} that is {@link AutoCloseable} is closed when
 * its {@code Config} is released.
 */
@DisplayName("RavelConfigProviderResolver - closing what a released configuration holds")
class RavelConfigCloseTest {

    private final RavelConfigProviderResolver resolver = new RavelConfigProviderResolver();

    private static ClassLoader loader(ClassLoader parent) {
        return new URLClassLoader(new URL[0], parent);
    }

    private ClassLoader loader() {
        return loader(getClass().getClassLoader());
    }

    private Config config(ConfigSource... sources) {
        return new RavelConfigBuilder().withSources(sources).build();
    }

    @Test
    void releaseConfig_closes_the_sources_and_the_converters() {
        var source = new ClosingSource();
        var converter = new ClosingConverter();
        Config config = new RavelConfigBuilder()
                .withSources(source)
                .withConverters(converter)
                .build();
        resolver.registerConfig(config, loader());

        resolver.releaseConfig(config);

        assertEquals(1, source.closed.get());
        assertEquals(1, converter.closed.get());
    }

    @Test
    void a_converter_of_a_boxed_type_and_its_primitive_is_closed_once() {
        var converter = new ClosingIntegerConverter();
        Config config = new RavelConfigBuilder().withConverter(Integer.class, 200, converter).build();

        resolver.releaseConfig(config);

        assertEquals(1, converter.closed.get());
    }

    @Test
    void releaseConfig_closes_a_configuration_it_never_registered_and_only_once() {
        var source = new ClosingSource();
        Config config = config(source);

        resolver.releaseConfig(config);
        resolver.releaseConfig(config);

        assertEquals(1, source.closed.get());
    }

    @Test
    void a_profiled_source_is_closed_once() {
        var source = new ClosingSource();
        Config config = config(source, MapConfigSource.of("profile", 100, Map.of("mp.config.profile", "dev")));

        resolver.releaseConfig(config);

        assertEquals(1, source.closed.get());
    }

    @Test
    void a_source_failing_to_close_does_not_keep_the_others_open() {
        var failing = new ClosingSource(new IllegalStateException("cannot close"));
        var interrupted = new ClosingSource(new InterruptedException("interrupted"));
        var source = new ClosingSource();

        resolver.releaseConfig(config(failing, interrupted, source));

        assertEquals(1, source.closed.get());
        org.junit.jupiter.api.Assertions.assertTrue(Thread.interrupted(), "the interrupt is kept");
    }

    @Test
    void releaseConfig_unregisters_a_configuration_from_every_class_loader() {
        ClassLoader first = loader();
        ClassLoader second = loader();
        Config config = config(new ClosingSource());
        resolver.registerConfig(config, first);
        resolver.registerConfig(config, second);

        resolver.releaseConfig(config);

        assertNotSame(config, resolver.getConfig(first));
        assertNotSame(config, resolver.getConfig(second));
    }

    @Test
    void releaseConfigs_closes_what_the_released_layer_holds() {
        ClassLoader layer = loader();
        var source = new ClosingSource();
        Config config = config(source);
        resolver.registerConfig(config, layer);
        resolver.registerConfig(config, loader(layer));

        resolver.releaseConfigs(layer);

        assertEquals(1, source.closed.get());
    }

    @Test
    void releaseConfigs_leaves_open_a_configuration_registered_outside_the_layer() {
        ClassLoader layer = loader();
        var source = new ClosingSource();
        Config config = config(source);
        resolver.registerConfig(config, layer);
        resolver.registerConfig(config, loader());

        resolver.releaseConfigs(layer);

        assertEquals(0, source.closed.get());
    }

    private static final class ClosingSource implements ConfigSource, AutoCloseable {
        private final AtomicInteger closed = new AtomicInteger();
        private final Exception failure;

        ClosingSource() {
            this(null);
        }

        ClosingSource(Exception failure) {
            this.failure = failure;
        }

        @Override public Set<String> getPropertyNames() { return Set.of(); }
        @Override public String getValue(String propertyName) { return null; }
        @Override public String getName() { return "closing"; }

        @Override
        public void close() throws Exception {
            closed.incrementAndGet();
            if (failure != null) {
                throw failure;
            }
        }
    }

    public static final class ClosingConverter implements Converter<StringBuilder>, AutoCloseable {
        private final AtomicInteger closed = new AtomicInteger();

        @Override public StringBuilder convert(String value) { return new StringBuilder(value); }
        @Override public void close() { closed.incrementAndGet(); }
    }

    private static final class ClosingIntegerConverter implements Converter<Integer>, AutoCloseable {
        private final transient AtomicInteger closed = new AtomicInteger();

        @Override public Integer convert(String value) { return Integer.valueOf(value); }
        @Override public void close() { closed.incrementAndGet(); }
    }
}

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
package io.vidocq.runtime.spi.config;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The configuration properties of the boot now starting or running in this JVM, given by its starter rather than
 * read from a file or the system properties: {@code @VidocqTest(properties)} hands them to the application it boots
 * in the test JVM, so the other tests of the JVM do not see them.
 *
 * <p>Internal: for {@code VidocqBootstrap} and the configuration sources that read them (the native one of
 * {@code vidocq-runtime-core}, the MicroProfile one of the Ravel extension); no compatibility promise. Their ordinal
 * is {@link #ORDINAL}, above the system properties (400).</p>
 */
public final class StartProperties {

    /** The ordinal of the sources that read these properties: above the system properties (400). */
    public static final int ORDINAL = 450;

    private static final AtomicReference<Map<String, String>> CURRENT = new AtomicReference<>(Map.of());

    private StartProperties() {
    }

    /** The properties of the current boot; empty when no boot was given any. */
    public static Map<String, String> current() {
        return CURRENT.get();
    }

    /** Sets the properties of the boot about to start (a copy of {@code properties}). */
    public static void set(Map<String, String> properties) {
        CURRENT.set(Map.copyOf(properties));
    }

    /** Forgets them, when the boot that had them stops. */
    public static void clear() {
        CURRENT.set(Map.of());
    }
}

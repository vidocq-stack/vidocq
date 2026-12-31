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
package io.vidocq.jakartaee.vauban.resources;

import java.util.concurrent.atomic.AtomicReference;

/**
 * What a {@code @Resource} site does when its {@code java:} name nothing binds: fail the start and the
 * injection ({@link Policy#FAIL}, the default), or inject {@code null} ({@link Policy#NULL}).
 *
 * <p>The policy is runtime configuration, read where the application runs, never at build: the system property
 * {@value #PROPERTY} first — `vidocq.resources.unbound=fail|null` —, then the value a runtime published through
 * {@link #publish(String)} (the Vidocq naming extension publishes the {@code vidocq.properties} value), then
 * {@link Policy#FAIL}. An unknown value is refused with an {@link IllegalArgumentException} naming it.
 */
public final class ResourceUnbound {

    /** The configuration property that sets the policy. */
    public static final String PROPERTY = "vidocq.resources.unbound";

    /** What an unbound name does. */
    public enum Policy {
        /** Fail the start and the injection. */
        FAIL,
        /** Inject {@code null}. */
        NULL
    }

    /** The policy a runtime published, {@code null} when none did. */
    private static final AtomicReference<Policy> PUBLISHED = new AtomicReference<>();

    private ResourceUnbound() {
    }

    /**
     * The policy in force: the system property, else the published value, else {@link Policy#FAIL}.
     *
     * @throws IllegalArgumentException when the property or the published value names no policy
     */
    public static Policy policy() {
        String property = System.getProperty(PROPERTY);
        if (property != null) {
            return parse(property);
        }
        Policy published = PUBLISHED.get();
        return published != null ? published : Policy.FAIL;
    }

    /**
     * Publishes the policy a runtime read from its configuration, replacing the previous one.
     *
     * @param value {@code fail} or {@code null}, case and surrounding blanks ignored
     * @throws IllegalArgumentException when the value names no policy
     */
    public static void publish(String value) {
        PUBLISHED.set(parse(value));
    }

    /** Clears the published policy, back to the system property and the default. */
    public static void reset() {
        PUBLISHED.set(null);
    }

    private static Policy parse(String value) {
        return switch (value.strip()) {
            case "fail" -> Policy.FAIL;
            case "null" -> Policy.NULL;
            default -> throw new IllegalArgumentException(
                    PROPERTY + " takes fail or null, not '" + value.strip() + "'");
        };
    }
}

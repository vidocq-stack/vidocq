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
package io.vidocq.runtime.junit;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the application support says and does around the session, without starting an application. */
class InProcessApplicationsTest {

    private final ClassLoader context = Thread.currentThread().getContextClassLoader();

    @AfterEach
    void restore() {
        InProcessApplications.close();
        Thread.currentThread().setContextClassLoader(context);
    }

    @Test
    void withoutTheSessionListenerTheClassIsToldWhatToRun() {
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> InProcessApplications.ensure(InProcessApplicationsTest.class));

        assertTrue(failure.getMessage().contains("session listener"), failure.getMessage());
    }

    @Test
    void aClassOutsideTheLayerIsToldSo() {
        InProcessApplications.open(context);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> InProcessApplications.ensure(io.vidocq.runtime.outsidefixture.Outside.class));

        assertTrue(failure.getMessage().contains("outside the application layer"), failure.getMessage());
    }

    @Test
    void aClassOfAPackageNeverInALayerIsToldSo() {
        InProcessApplications.open(context);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> InProcessApplications.ensure(InProcessApplicationsTest.class));

        assertTrue(failure.getMessage().contains("never loaded from an application layer"), failure.getMessage());
    }

    @Test
    void afterAClassTheContextClassLoaderIsTheOneOfBeforeTheSession() throws IOException {
        InProcessApplications.open(context);
        try (URLClassLoader application = new URLClassLoader(new URL[0], context)) {
            Thread.currentThread().setContextClassLoader(application);

            InProcessApplications.afterClass();

            assertSame(context, Thread.currentThread().getContextClassLoader());
        }
    }

    @Test
    void aDiscoveryLoadsThroughTheFacadeThenGivesTheContextClassLoaderBack() {
        TestLayerFacade facade = InProcessApplications.open(context);

        InProcessApplications.discoveryStarted();
        assertSame(facade, Thread.currentThread().getContextClassLoader());

        InProcessApplications.discoveryFinished();
        assertSame(context, Thread.currentThread().getContextClassLoader());
    }

    @Test
    void aDiscoveryInsideARunningApplicationKeepsItsContextClassLoader() throws IOException {
        InProcessApplications.open(context);
        try (URLClassLoader application = new URLClassLoader(new URL[0], context)) {
            Thread.currentThread().setContextClassLoader(application);

            InProcessApplications.discoveryStarted();
            assertSame(application, Thread.currentThread().getContextClassLoader());

            InProcessApplications.discoveryFinished();
            assertSame(application, Thread.currentThread().getContextClassLoader());
        }
    }

    @Test
    void aDiscoveryWithoutASessionChangesNothing() {
        InProcessApplications.close();

        InProcessApplications.discoveryStarted();
        InProcessApplications.discoveryFinished();

        assertSame(context, Thread.currentThread().getContextClassLoader());
    }

    @Test
    void afterAClassWithoutASessionNothingChanges() {
        Thread.currentThread().setContextClassLoader(getClass().getClassLoader());

        InProcessApplications.afterClass();

        assertSame(getClass().getClassLoader(), Thread.currentThread().getContextClassLoader());
    }

    @Test
    void destroyingAnInstanceWithoutARunningApplicationDoesNothing() {
        assertDoesNotThrow(() -> InProcessApplications.destroy(String.class, "an instance"));
    }

    @Test
    void aSessionTakesTheLayersOfTheSessionBeforeIt() {
        TestLayerFacade discovery = InProcessApplications.open(context);
        InProcessApplications.close();

        TestLayerFacade execution = InProcessApplications.open(context);

        assertSame(discovery, execution);
    }

    @Test
    void aSessionOverAnotherParentHasLayersOfItsOwn() throws IOException {
        TestLayerFacade first = InProcessApplications.open(context);
        InProcessApplications.close();

        try (URLClassLoader other = new URLClassLoader(new URL[0], context)) {
            assertNotSame(first, InProcessApplications.open(other));
        }
    }

    @Test
    void aClassOfAnotherSessionsLayerIsToldSo() throws Exception {
        InProcessApplications.open(context);
        URL classes = io.vidocq.runtime.outsidefixture.Outside.class.getProtectionDomain().getCodeSource()
                .getLocation();

        try (URLClassLoader layer = new URLClassLoader(new URL[] {classes}, null)) {
            Class<?> elsewhere = layer.loadClass(io.vidocq.runtime.outsidefixture.Outside.class.getName());
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> InProcessApplications.ensure(elsewhere));

            assertTrue(failure.getMessage().contains("an application layer of another launcher session"),
                    failure.getMessage());
        }
    }

    @Test
    void aClassOfTheParentNamesTheRunnerThatResolvedItTooEarly() {
        InProcessApplications.open(context);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> InProcessApplications.ensure(io.vidocq.runtime.outsidefixture.Outside.class));

        assertTrue(failure.getMessage().contains("Rerun Failed Tests"), failure.getMessage());
        assertTrue(failure.getMessage().contains(EarlyTestLayer.class.getName()), failure.getMessage());
    }

    @Test
    void anEarlyLayerDuringASessionChangesNothing() {
        InProcessApplications.open(context);

        assertNull(InProcessApplications.installEarly(context));
        assertSame(context, Thread.currentThread().getContextClassLoader());
    }

    @Test
    void anEarlyLayerIsInstalledOnce() {
        InProcessApplications.close();
        TestLayerFacade early = InProcessApplications.installEarly(context);

        assertNull(InProcessApplications.installEarly(early));
        assertSame(early, Thread.currentThread().getContextClassLoader());
        assertSame(early, InProcessApplications.open(early));
    }

    @Test
    void aSessionOnAnotherLoaderStillEndsTheEarlyLayer() throws IOException {
        InProcessApplications.close();
        TestLayerFacade early = InProcessApplications.installEarly(context);

        try (URLClassLoader other = new URLClassLoader(new URL[0], context)) {
            Thread.currentThread().setContextClassLoader(other);
            TestLayerFacade session = InProcessApplications.open(other);

            assertNotSame(early, session);
            assertSame(other, session.getParent());
            assertSame(other, Thread.currentThread().getContextClassLoader());
        }
    }

    @Test
    void closingTwiceIsHarmless() {
        InProcessApplications.open(context);

        assertDoesNotThrow(InProcessApplications::close);
        assertDoesNotThrow(InProcessApplications::close);
    }
}

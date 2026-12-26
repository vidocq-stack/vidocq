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
package io.vidocq.runtime.extensions.jakartaee.web.huygens.concurrency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.vauban.naming.Binder;
import io.vidocq.vauban.naming.JndiTarget;
import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedThreadFactory;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The default names ConcurrencyNames binds, and the resolvability rule. */
class ConcurrencyNamesTest {

    /** Records what is bound. */
    private static final class Recorder implements Binder {
        final Map<String, JndiTarget> bound = new LinkedHashMap<>();

        @Override
        public Binder bind(String name, JndiTarget target) {
            bound.put(name, target);
            return this;
        }
    }

    @Test
    void everyDefaultNameIsBoundToItsResourceTypeWhenResolvable() {
        var recorder = new Recorder();

        new ConcurrencyNames(bean -> true).bind(recorder);

        assertEquals(4, recorder.bound.size(), "the four platform names");
        assertEquals(ManagedExecutorService.class, ((JndiTarget.Bean) recorder.bound.get("java:comp/DefaultManagedExecutorService")).type());
        assertEquals(ManagedScheduledExecutorService.class,
                ((JndiTarget.Bean) recorder.bound.get("java:comp/DefaultManagedScheduledExecutorService")).type());
        assertEquals(ManagedThreadFactory.class, ((JndiTarget.Bean) recorder.bound.get("java:comp/DefaultManagedThreadFactory")).type());
        assertEquals(ContextService.class, ((JndiTarget.Bean) recorder.bound.get("java:comp/DefaultContextService")).type());
    }

    @Test
    void nothingIsBoundWhenTheContainerHasNoBeanOfTheType() {
        var recorder = new Recorder();

        new ConcurrencyNames(bean -> false).bind(recorder);

        assertTrue(recorder.bound.isEmpty(), "an application without the Huygens beans declares nothing");
    }

    @Test
    void onlyTheResolvableNamesAreBound() {
        var recorder = new Recorder();

        new ConcurrencyNames(bean -> bean.type() == ManagedExecutorService.class).bind(recorder);

        assertEquals(1, recorder.bound.size());
        assertTrue(recorder.bound.containsKey("java:comp/DefaultManagedExecutorService"));
    }
}

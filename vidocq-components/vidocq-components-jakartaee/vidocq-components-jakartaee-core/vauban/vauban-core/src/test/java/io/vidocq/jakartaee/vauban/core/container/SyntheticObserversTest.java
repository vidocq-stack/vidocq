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

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.vidocq.jakartaee.vauban.core.bean.model.ObserverDescriptor;
import io.vidocq.jakartaee.vauban.core.extensions.VaubanSyntheticObserverBuilder;
import jakarta.enterprise.context.Initialized;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.context.SessionScoped;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticObserver;
import jakarta.enterprise.inject.spi.EventContext;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("A synthetic observer several sources hold is registered once (BUG-20261205-73)")
class SyntheticObserversTest {

    public static class Recorder implements SyntheticObserver<String> {
        @Override
        public void observe(EventContext<String> event, Parameters params) {
            // the tests read the registrations only
        }
    }

    private final List<ObserverDescriptor> observers = new ArrayList<>();
    private final SyntheticObservers synthetic = new SyntheticObservers(observers);

    private static VaubanSyntheticObserverBuilder<String> observer(
            Consumer<VaubanSyntheticObserverBuilder<String>> given) {
        var builder = new VaubanSyntheticObserverBuilder<>(String.class);
        builder.observeWith(Recorder.class);
        given.accept(builder);
        return builder;
    }

    private static VaubanSyntheticObserverBuilder<String> named(String... names) {
        return observer(builder -> builder.withParam("names", names));
    }

    @Test
    @DisplayName("identical observers of one source all stay, and a later source adds those it has more of")
    void theSourceWithTheMostGivesTheCount() {
        synthetic.addAll(List.of(named("a", "b"), named("c"), named("c")));
        assertEquals(3, observers.size());

        synthetic.addAll(List.of(named("c"), named("a", "b")));
        assertEquals(3, observers.size(), "an earlier source gave them");

        synthetic.addAll(List.of(named("a", "b"), named("a", "b")));
        assertEquals(4, observers.size(), "the second one is another observer");
    }

    @Test
    @DisplayName("whatever an extension gives an observer tells it from another")
    void everyPropertyTellsTwoObserversApart() {
        var each = List.of(
                observer(_ -> { }),
                observer(builder -> builder.priority(7)),
                observer(builder -> builder.async(true)),
                observer(builder -> builder.transactionPhase(TransactionPhase.AFTER_SUCCESS)),
                observer(builder -> builder.transactionPhase(TransactionPhase.AFTER_FAILURE)),
                observer(builder -> builder.qualifier(Initialized.Literal.of(RequestScoped.class))),
                observer(builder -> builder.qualifier(Initialized.Literal.of(SessionScoped.class))),
                observer(builder -> builder.withParam("type", String.class)),
                observer(builder -> builder.withParam("type", "java.lang.String")));

        each.forEach(observer -> synthetic.addAll(List.of(observer)));
        assertEquals(each.size(), observers.size());

        each.forEach(observer -> synthetic.addAll(List.of(observer)));
        assertEquals(each.size(), observers.size());
    }
}

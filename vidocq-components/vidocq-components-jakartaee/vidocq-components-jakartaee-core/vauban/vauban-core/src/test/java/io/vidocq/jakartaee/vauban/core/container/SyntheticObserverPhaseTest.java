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

import jakarta.enterprise.event.TransactionPhase;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.Synthesis;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticObserver;
import jakarta.enterprise.inject.spi.DefinitionException;
import jakarta.enterprise.inject.spi.EventContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The transaction phase an extension gives a synthetic observer, {@code SyntheticObserverBuilder.transactionPhase}. */
@DisplayName("The transaction phase of a synthetic observer (Vidocq/vidocq#1239)")
class SyntheticObserverPhaseTest {

    public static class Observer implements SyntheticObserver<String> {
        @Override
        public void observe(EventContext<String> event, Parameters params) {
            // the tests read the registration only
        }
    }

    public static class BeforeCompletionExtension implements BuildCompatibleExtension {
        @Synthesis
        public void synthesize(SyntheticComponents components) {
            components.addObserver(String.class).transactionPhase(TransactionPhase.BEFORE_COMPLETION)
                    .observeWith(Observer.class);
        }
    }

    public static class AsynchronousExtension implements BuildCompatibleExtension {
        @Synthesis
        public void synthesize(SyntheticComponents components) {
            components.addObserver(String.class).transactionPhase(TransactionPhase.AFTER_SUCCESS).async(true)
                    .observeWith(Observer.class);
        }
    }

    @Test
    @DisplayName("the ObserverMethod reports it")
    void isReported() {
        try (var container = VaubanContainer.builder().addBeanClass(BeforeCompletionExtension.class).build()) {
            var observer = container.getBeanManager().resolveObserverMethods("event").iterator().next();

            assertEquals(TransactionPhase.BEFORE_COMPLETION, observer.getTransactionPhase());
        }
    }

    @Test
    @DisplayName("an observer both transactional and asynchronous is a definition error, as its Javadoc says")
    void refusesAnAsynchronousObserver() {
        var builder = VaubanContainer.builder().addBeanClass(AsynchronousExtension.class);

        var refused = assertThrows(DefinitionException.class, builder::build);

        assertTrue(refused.getMessage().contains("AFTER_SUCCESS") && refused.getMessage().contains("asynchronous"),
                refused::getMessage);
    }
}

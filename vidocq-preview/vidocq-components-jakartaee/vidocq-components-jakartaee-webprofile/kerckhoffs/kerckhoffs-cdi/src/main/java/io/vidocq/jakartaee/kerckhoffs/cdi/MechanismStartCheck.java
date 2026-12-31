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
package io.vidocq.jakartaee.kerckhoffs.cdi;

import jakarta.enterprise.event.Startup;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticObserver;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.enterprise.inject.spi.EventContext;
import jakarta.security.enterprise.authentication.mechanism.http.HttpAuthenticationMechanism;
import jakarta.security.enterprise.authentication.mechanism.http.HttpAuthenticationMechanismHandler;
import jakarta.security.enterprise.identitystore.RememberMeIdentityStore;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Stops the start of an application whose every request would fail: several authentication mechanisms that nothing
 * chooses between (Jakarta Security 4.0, section 2.2.1), or a mechanism with {@code @RememberMe} and no
 * {@link RememberMeIdentityStore} (section 2.4.6).
 *
 * <p>{@link KerckhoffsExtension} registers it as a synthetic observer of {@link Startup}, with what it read in the
 * classes as parameters. Which beans are enabled is asked of the container at start: an alternative may replace a
 * mechanism. No mechanism is created, since it may belong to a request.
 */
public final class MechanismStartCheck implements SyntheticObserver<Startup> {

    /** Parameter: the definitions a mechanism was registered for, {@code @Name on class}. */
    static final String DEFINITIONS = "definitions";
    /** Parameter: the names of the mechanism classes that have {@code @RememberMe}. */
    static final String REMEMBER_ME = "rememberMe";

    /** Early, before the application's observers; not 0, which a Vauban without BUG-20261113-11 reads as none. */
    static final int PRIORITY = 1;

    @Override
    public void observe(EventContext<Startup> event, Parameters params) {
        CDI<Object> cdi = CDI.current();
        Instance<HttpAuthenticationMechanism> mechanisms =
                cdi.select(HttpAuthenticationMechanism.class, Any.Literal.INSTANCE);
        List<Class<?>> enabled = new ArrayList<>();
        for (var mechanism : mechanisms.handles()) enabled.add(mechanism.getBean().getBeanClass());

        List<String> problems = new ArrayList<>();
        List<String> names = names(enabled, params.get(DEFINITIONS, String[].class));
        // Both: an alternative makes several mechanisms one, and one definition may have two beans, since Vauban's
        // annotation processor records it without a qualifier of the application, which it cannot load.
        if (names.size() > 1 && mechanisms.isAmbiguous()
                && cdi.select(HttpAuthenticationMechanismHandler.class).isUnsatisfied()) {
            problems.add("several authentication mechanisms are enabled and nothing chooses between them: "
                    + String.join(", ", names)
                    + ". Keep one, or write a bean that implements HttpAuthenticationMechanismHandler");
        }
        Instance<RememberMeIdentityStore> stores = cdi.select(RememberMeIdentityStore.class);
        if (!stores.isResolvable()) {
            List<String> remembering = List.of(params.get(REMEMBER_ME, String[].class));
            enabled.stream().map(Class::getName).filter(remembering::contains).forEach(name ->
                    problems.add("@RememberMe of " + name + " needs one store for its tokens, and "
                            + (stores.isUnsatisfied() ? "no bean implements" : "several beans implement")
                            + " RememberMeIdentityStore"));
        }
        if (!problems.isEmpty()) {
            throw new DeploymentException("Every request would fail: " + String.join("; ", problems));
        }
    }

    /** The mechanisms as the application wrote them: its own classes, and the definitions behind the built-in ones. */
    private static List<String> names(List<Class<?>> enabled, String[] definitions) {
        return Stream.concat(enabled.stream().filter(type -> type != HttpAuthenticationMechanism.class)
                .map(Class::getName), Stream.of(definitions)).sorted().toList();
    }
}

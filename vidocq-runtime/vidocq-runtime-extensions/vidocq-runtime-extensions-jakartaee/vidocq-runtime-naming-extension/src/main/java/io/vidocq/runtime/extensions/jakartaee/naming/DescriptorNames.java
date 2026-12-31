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
package io.vidocq.runtime.extensions.jakartaee.naming;

import io.vidocq.jakartaee.vauban.naming.JndiName;
import io.vidocq.jakartaee.vauban.naming.JndiNameProvider;
import jakarta.inject.Singleton;

import javax.naming.InitialContext;
import javax.naming.NameNotFoundException;
import javax.naming.NamingException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * The names the environment elements of {@code web.xml} and of the web fragments declare: an {@code <env-entry>}
 * answers its value, and a reference with a {@code <lookup-name>} what that name answers. Foy reads the elements and
 * leaves them to this provider ({@link DescriptorReader}).
 *
 * <p>A name {@code vidocq.properties} declares is left to it, and so is, as for every provider, one a
 * {@code JndiBindings} bean binds. A name of the descriptors wins over the pool of that name ({@link PoolNames}).
 */
@Singleton
public class DescriptorNames implements JndiNameProvider {

    private static final AtomicReference<DescriptorEnvironment> ENVIRONMENT =
            new AtomicReference<>(DescriptorEnvironment.EMPTY);

    /** Publishes what the next container answers. */
    static void declare(DescriptorEnvironment environment) {
        ENVIRONMENT.set(environment);
    }

    /** Whether the descriptors answer this name, which {@code vidocq.properties} does not declare. */
    static boolean declares(String name) {
        return ENVIRONMENT.get().answers(name) && !ConfiguredNames.declares(name);
    }

    @Override
    public Optional<Object> lookup(JndiName name) throws NamingException {
        String asked = name.toString();
        if (!declares(asked)) {
            return Optional.empty();
        }
        DescriptorEnvironment environment = ENVIRONMENT.get();
        Object value = environment.values().get(asked);
        return Optional.of(value != null ? value : linked(asked, environment.links().get(asked)));
    }

    @SuppressWarnings("BanJNDI") // the <lookup-name> the application itself declares, never user input
    private static Object linked(String name, String target) throws NamingException {
        try {
            return new InitialContext().lookup(target);
        } catch (NameNotFoundException unbound) {
            var failure = new NameNotFoundException(name + " has the <lookup-name> " + target
                    + ", which nothing answers");
            failure.setRootCause(unbound);
            throw failure;
        }
    }

    /** Each prefix of a name the descriptors answer, such as {@code java:comp/env/jdbc}. */
    @Override
    public boolean isContext(JndiName name) {
        DescriptorEnvironment environment = ENVIRONMENT.get();
        String prefix = name + "/";
        return Stream.concat(environment.values().keySet().stream(), environment.links().keySet().stream())
                .anyMatch(declared -> declared.startsWith(prefix));
    }
}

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

import io.vidocq.jakartaee.vauban.naming.JndiName;
import io.vidocq.jakartaee.vauban.naming.JndiNameProvider;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import javax.naming.InitialContext;
import javax.naming.NameNotFoundException;
import javax.naming.NamingException;

/**
 * The creator of the synthetic {@link JndiNameProvider} bean that answers the derived name of a {@code @Resource}
 * site that gives none with the platform default resource of its type ({@link ResourcePlatformDefaults}).
 *
 * <p>The naming service asks a provider only for a name nothing declares: a {@code JndiBindings} bean that binds
 * the derived name wins, and so does another provider that answers it, as the platform asks ("in the absence of such a binding", Jakarta EE Platform 11 §5.19
 * and §5.21).
 *
 * <p>The names travel as parallel {@code String[]} parameters, recorded at build: the extension reads no
 * configuration, and a container that freezes its extensions keeps the parameters with the bean.
 */
public final class ResourceDefaultsCreator implements SyntheticBeanCreator<JndiNameProvider> {

    /** The derived names of the sites. */
    public static final String NAMES = "derivedNames";

    /** The platform default name each one falls back to. */
    public static final String DEFAULTS = "platformDefaults";

    @Override
    public JndiNameProvider create(Instance<Object> lookup, Parameters params) {
        String[] names = params.get(NAMES, String[].class, new String[0]);
        String[] defaults = params.get(DEFAULTS, String[].class, new String[0]);
        Map<String, String> fallbacks = HashMap.newHashMap(names.length);
        for (int i = 0; i < names.length; i++) {
            fallbacks.put(names[i], defaults[i]);
        }
        return new Defaults(fallbacks);
    }

    /** The defaults, by derived name: a fallback, as another provider that answers a derived name binds it. */
    private record Defaults(Map<String, String> fallbacks) implements JndiNameProvider {

        @Override
        public Optional<Object> lookup(JndiName name) throws NamingException {
            String platformDefault = fallbacks.get(name.toString());
            return platformDefault == null ? Optional.empty() : Optional.of(resource(name, platformDefault));
        }

        @Override
        public boolean isFallback() {
            return true;
        }
    }

    @SuppressWarnings("BanJNDI") // Vidocq's own java: naming, which deserializes nothing
    private static Object resource(JndiName name, String platformDefault) throws NamingException {
        try {
            return new InitialContext().lookup(platformDefault);
        } catch (NameNotFoundException unbound) {
            var failure = new NameNotFoundException(name + " is bound to nothing in the running container, nor is "
                    + platformDefault + ", the platform default of its type");
            failure.setRootCause(unbound);
            throw failure;
        }
    }
}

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
package io.vidocq.runtime.it.ravelconfig;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** Reads its shop name from the deployment's configuration ({@code vidocq.properties}). */
@ApplicationScoped
public class MenuService {

    @Inject
    @ConfigProperty(name = "shop.name")
    String shopName;

    /** Written in UTF-8 in {@code vidocq.properties}. */
    @Inject
    @ConfigProperty(name = "shop.chef")
    String chef;

    /** Written in UTF-8 in {@code application.properties}. */
    @Inject
    @ConfigProperty(name = "shop.city")
    String city;

    /** Written in UTF-8 in {@code META-INF/microprofile-config.properties}. */
    @Inject
    @ConfigProperty(name = "shop.pastry")
    String pastry;

    // Exactly one Config bean at boot: a fallback frozen at build time once made it ambiguous.
    @Inject
    Config config;

    public String shopName() {
        return shopName;
    }

    public String chef() {
        return chef;
    }

    public String city() {
        return city;
    }

    public String pastry() {
        return pastry;
    }

    public Config config() {
        return config;
    }
}

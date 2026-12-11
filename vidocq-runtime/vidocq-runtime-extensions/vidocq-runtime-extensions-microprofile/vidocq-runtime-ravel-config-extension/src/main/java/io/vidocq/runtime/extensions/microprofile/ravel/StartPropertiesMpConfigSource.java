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
package io.vidocq.runtime.extensions.microprofile.ravel;

import io.vidocq.runtime.spi.config.StartProperties;

import java.util.Map;
import java.util.Set;

/**
 * The properties given to the boot ({@link StartProperties}), as a MicroProfile source: when Ravel is there, its
 * sources replace the native ones of {@code vidocq-runtime-core}, so {@code @VidocqTest(properties)} reaches the
 * application through this one.
 */
public final class StartPropertiesMpConfigSource implements org.eclipse.microprofile.config.spi.ConfigSource {

    @Override
    public Map<String, String> getProperties() {
        return StartProperties.current();
    }

    @Override
    public Set<String> getPropertyNames() {
        return StartProperties.current().keySet();
    }

    @Override
    public String getValue(String propertyName) {
        return StartProperties.current().get(propertyName);
    }

    @Override
    public String getName() {
        return "StartProperties";
    }

    @Override
    public int getOrdinal() {
        return StartProperties.ORDINAL;
    }
}

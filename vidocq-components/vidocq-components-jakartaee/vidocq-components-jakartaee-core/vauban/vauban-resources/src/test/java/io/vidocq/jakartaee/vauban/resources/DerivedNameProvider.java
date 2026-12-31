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
import jakarta.enterprise.inject.literal.NamedLiteral;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.inject.Singleton;
import java.util.Optional;
import javax.sql.DataSource;

/** Answers the derived name of {@link TypeOnlyBean#byFieldType}, as a web descriptor that binds it does. */
@Singleton
class DerivedNameProvider implements JndiNameProvider {

    @Override
    public Optional<Object> lookup(JndiName name) {
        return name.toString().equals("java:comp/env/io.vidocq.jakartaee.vauban.resources.TypeOnlyBean/byFieldType")
                ? Optional.of(CDI.current().select(DataSource.class, NamedLiteral.of("orders")).get())
                : Optional.empty();
    }
}

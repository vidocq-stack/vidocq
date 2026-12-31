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
package io.vidocq.jakartaee.vauban.moduleit.privatector.alone;

import jakarta.enterprise.context.Dependent;

/**
 * The only bean of its package, with a private constructor: the package has no component, field or method the
 * provider could write in source, and the container still builds the bean through the lookup its provider grants
 * (vauban#694). The package is neither exported nor opened.
 */
@Dependent
public class AloneBean {

    private final String origin;

    private AloneBean() {
        this.origin = "private constructor";
    }

    public String origin() {
        return origin;
    }
}

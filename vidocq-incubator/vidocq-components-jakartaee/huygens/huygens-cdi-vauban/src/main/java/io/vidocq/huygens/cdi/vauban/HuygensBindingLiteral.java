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
package io.vidocq.huygens.cdi.vauban;

import jakarta.enterprise.util.AnnotationLiteral;

/**
 * The {@link HuygensBinding} instance of a definition name, for a naming service
 * that binds the name to the definition's bean (PLAN.md point 2) — the same literal
 * the build compatible extension qualifies the bean with.
 */
public final class HuygensBindingLiteral extends AnnotationLiteral<HuygensBinding> implements HuygensBinding { // NOSONAR java:S2160 - AnnotationLiteral implements equals and hashCode of an annotation, from its members

    private final String value;

    public HuygensBindingLiteral(String value) {
        this.value = value;
    }

    @Override
    public String value() {
        return value;
    }
}

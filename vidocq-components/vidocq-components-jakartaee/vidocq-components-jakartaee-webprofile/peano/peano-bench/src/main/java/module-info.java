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

@SuppressWarnings("requires-automatic")
module io.vidocq.jakartaee.peano.bench {
    requires jakarta.el;
    requires io.vidocq.jakartaee.peano.core;
    requires io.vidocq.jakartaee.peano.api;
    requires static io.vidocq.jakartaee.peano.compiler;
    requires jmh.core;
    // Build-only archive validation; peano-bench is never published.
    requires jdk.jfr;
    requires org.glassfish.expressly;
    uses jakarta.el.ExpressionFactory;
    exports io.vidocq.jakartaee.peano.bench to jmh.core;
    exports io.vidocq.jakartaee.peano.bench.jmh_generated to jmh.core;
    // The reflective Expressly baseline needs access to the public model getter.
    exports io.vidocq.jakartaee.peano.bench.model to jakarta.el;
    provides io.vidocq.jakartaee.peano.spi.AccessorProvider with io.vidocq.jakartaee.peano.bench.model.Model__PeanoAccessors;
}

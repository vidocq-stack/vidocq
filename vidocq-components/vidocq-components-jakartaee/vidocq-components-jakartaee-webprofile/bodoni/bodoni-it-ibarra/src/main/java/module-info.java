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

/**
 * Test application whose pages Ibarra precompiles at {@code process-classes}.
 *
 * <p>Requiring {@code io.vidocq.jakartaee.bodoni.core} makes Bodoni's {@code META-INF/*.tld}
 * reachable to Ibarra's TLD discovery and lets the generated pages construct the
 * exported tag handlers and call the {@code fn:} functions directly. No package is
 * exported; only the resources-only {@code i18n} package (the {@code fmt:} bundles) is opened.
 */
module io.vidocq.jakartaee.bodoni.it.ibarra {
    requires io.vidocq.jakartaee.ibarra.api;
    requires io.vidocq.jakartaee.peano.api;
    requires io.vidocq.jakartaee.bodoni.core;

    // fmt: resolves bundles by name at run time (Bodoni PLAN.md, open question 4); a library module
    // cannot see a bundle in an encapsulated package of the application module.
    opens io.vidocq.jakartaee.bodoni.it.ibarra.i18n;
}

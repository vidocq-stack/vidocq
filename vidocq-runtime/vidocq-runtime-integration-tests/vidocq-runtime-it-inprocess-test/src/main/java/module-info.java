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
module com.acme.inprocess {
    requires jakarta.cdi;
    requires jakarta.inject;
    requires jakarta.ws.rs;
    requires org.eclipse.microprofile.config;

    requires io.vidocq.runtime.extensions.jakartaee.core.cassini;
    requires io.vidocq.runtime.extensions.microprofile.ravel;
    requires io.vidocq.vauban.core;
    // ConsoleLoggingTest: the root handlers of java.util.logging after a start (BUG-20261222-01)
    requires java.logging;
    // SessionPerRequestTest: the options of the test JVM, given to the runner's (BUG-20261222-22)
    requires java.management;

    // ServiceProvidersTest: a provider found once through the context class loader (BUG-20261219-60)
    uses java.util.spi.ToolProvider;
    provides java.util.spi.ToolProvider with com.acme.inprocess.DemoTool;
}

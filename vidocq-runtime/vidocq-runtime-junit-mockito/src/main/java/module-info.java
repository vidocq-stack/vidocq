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
 * {@code @InjectMock} for the in-process {@code @VidocqTest}: Mockito builds the mock, Vauban's
 * {@code InstanceOverrides} puts it behind the client proxies of the bean. An application has this jar in test scope,
 * on the class path next to JUnit, where JUnit finds the extension through {@code @ExtendWith}.
 */
module io.vidocq.runtime.junit.mockito {
    // @InjectMock is meta-annotated with @ExtendWith and its extension implements JUnit types: the test reads them.
    requires transitive org.junit.jupiter.api;
    requires org.mockito;
    // The application under test has the runtime: CDI and Vauban's InstanceOverrides are there when a test runs.
    requires static jakarta.cdi;
    requires static io.vidocq.jakartaee.vauban.api;
    exports io.vidocq.runtime.junit.mockito;
}

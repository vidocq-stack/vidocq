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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.codegen;

import jakarta.inject.Singleton;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.logging.Logger;

/**
 * What the build knows of the {@code @Default} pool: a bean of type {@link DataSource} that no application ever
 * runs, listed in this jar's {@code META-INF/vauban-beans.list} for Vauban's processor (Vidocq/vidocq#1292).
 *
 * <p>The pool of {@code vidocq.pool.url} is a bean the pool extension adds when the application starts
 * ({@code MansartPoolHolder}), after the build has checked the injections of the application. With nothing in sight
 * that has the bean type {@link DataSource}, the processor failed the build on a plain {@code @Inject DataSource}
 * with {@code Unsatisfied dependency}, while {@code Instance<DataSource>}, which a build does not check, worked.
 * The processor reads the beans of the jars of its processor path as class files, loads and runs nothing of them:
 * this class only has to look like {@code MansartPoolHolder} to it, {@code @Singleton}, with {@link DataSource} as a
 * direct interface and no qualifier. At run time the real holder serves the injection; this class is never
 * instantiated, and does not belong on the class path of an application.
 *
 * <p>{@code DefaultPoolBeanStandInTest} keeps it in step with {@code MansartPoolHolder}.
 */
@Singleton
public class DefaultPoolBeanStandIn implements DataSource {

    private static final String NEVER = "A stand-in for the build: the pool extension serves the @Default DataSource";

    @Override
    public Connection getConnection() throws SQLException {
        throw new UnsupportedOperationException(NEVER);
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        throw new UnsupportedOperationException(NEVER);
    }

    @Override
    public PrintWriter getLogWriter() throws SQLException {
        throw new UnsupportedOperationException(NEVER);
    }

    @Override
    public void setLogWriter(PrintWriter out) throws SQLException {
        throw new UnsupportedOperationException(NEVER);
    }

    @Override
    public void setLoginTimeout(int seconds) throws SQLException {
        throw new UnsupportedOperationException(NEVER);
    }

    @Override
    public int getLoginTimeout() throws SQLException {
        throw new UnsupportedOperationException(NEVER);
    }

    @Override
    public Logger getParentLogger() {
        throw new UnsupportedOperationException(NEVER);
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        throw new UnsupportedOperationException(NEVER);
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) throws SQLException {
        throw new UnsupportedOperationException(NEVER);
    }
}

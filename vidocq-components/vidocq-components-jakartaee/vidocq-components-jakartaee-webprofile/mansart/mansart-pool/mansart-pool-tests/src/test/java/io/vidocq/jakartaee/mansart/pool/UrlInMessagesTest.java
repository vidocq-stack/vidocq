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
package io.vidocq.jakartaee.mansart.pool;

import io.vidocq.jakartaee.mansart.pool.core.MansartDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A JDBC URL may carry the database password ({@code ?password=}, {@code ;password=}, {@code user:password@host},
 * Oracle's {@code user/password@host}). The pool's own messages show only its sub-protocol, so a boot failure or a
 * log line never prints the password, nor the host it reaches.
 */
class UrlInMessagesTest {

    private static final String PASSWORD = "s3cretPw";
    private static final String HOST = "db.internal.example";

    @TempDir
    Path services;

    static Stream<String[]> credentialUrls() {
        return Stream.of(
                new String[]{"jdbc:postgresql://" + HOST + ":5432/shop?user=app&password=" + PASSWORD,
                        "jdbc:postgresql:…"},
                new String[]{"jdbc:sqlserver://" + HOST + ";user=app;password=" + PASSWORD, "jdbc:sqlserver:…"},
                new String[]{"jdbc:mysql://app:" + PASSWORD + "@" + HOST + "/shop", "jdbc:mysql:…"},
                new String[]{"jdbc:oracle:thin:scott/" + PASSWORD + "@" + HOST + ":1521/XE", "jdbc:oracle:…"});
    }

    @ParameterizedTest
    @MethodSource("credentialUrls")
    void aMissingDriverShowsTheSubProtocolOnly(String url, String shown) {
        PoolConfig config = config(url);
        Throwable failure;
        try (MansartDataSource ds = MansartDataSource.of(config)) {
            failure = catchThrowable(ds::getConnection);
        }
        assertThat(failure).isInstanceOf(SQLException.class)
                .hasMessageContaining("No JDBC driver accepts " + shown);
        assertNoSecretIn(failure);
    }

    @ParameterizedTest
    @MethodSource("credentialUrls")
    void driverClassForShowsTheSubProtocolOnly(String url, String shown) {
        Throwable failure = catchThrowable(() -> MansartDataSource.driverClassFor(url));
        assertThat(failure).hasMessageContaining("No JDBC driver accepts " + shown);
        assertNoSecretIn(failure);
    }

    @ParameterizedTest
    @MethodSource("credentialUrls")
    void aDriverThatOpensNoConnectionShowsTheSubProtocolOnly(String url, String shown) throws Exception {
        Throwable failure;
        try (URLClassLoader loader = loaderListing(NoConnectionDriver.class)) {
            Thread thread = Thread.currentThread();
            ClassLoader previous = thread.getContextClassLoader();
            thread.setContextClassLoader(loader);
            try (MansartDataSource ds = MansartDataSource.of(config(url))) {
                failure = catchThrowable(ds::getConnection);
            } finally {
                thread.setContextClassLoader(previous);
            }
        }
        assertThat(failure).isInstanceOf(SQLException.class)
                .hasMessageContaining("accepted " + shown + " but opened no connection");
        assertNoSecretIn(failure);
    }

    @ParameterizedTest
    @MethodSource("credentialUrls")
    void theConfigurationPrintsNeitherThePasswordNorTheHost(String url, String shown) {
        PoolConfig config = PoolConfig.builder().jdbcUrl(url).username("app").password("other" + PASSWORD)
                .driverProperty("password", "prop" + PASSWORD).build();
        assertThat(config.toString())
                .contains(shown)
                .doesNotContain(PASSWORD)
                .doesNotContain(HOST);
    }

    @Test
    void aUrlThatCannotBeReadShowsNothingOfIt() {
        assertThat(PoolConfig.redactedJdbcUrl(null)).isEqualTo("jdbc:…");
        assertThat(PoolConfig.redactedJdbcUrl("")).isEqualTo("jdbc:…");
        assertThat(PoolConfig.redactedJdbcUrl("postgresql://" + HOST)).isEqualTo("jdbc:…");
        assertThat(PoolConfig.redactedJdbcUrl("jdbc:")).isEqualTo("jdbc:…");
        assertThat(PoolConfig.redactedJdbcUrl("jdbc::" + HOST)).isEqualTo("jdbc:…");
        assertThat(PoolConfig.redactedJdbcUrl("jdbc:" + PASSWORD)).isEqualTo("jdbc:…");
        assertThat(PoolConfig.redactedJdbcUrl("jdbc:a b:" + HOST)).isEqualTo("jdbc:…");
        assertThat(PoolConfig.redactedJdbcUrl("jdbc:app/" + PASSWORD + "@x:" + HOST)).isEqualTo("jdbc:…");
        assertThat(PoolConfig.redactedJdbcUrl("JDBC:H2:mem:x")).isEqualTo("jdbc:H2:…");
        assertThat(PoolConfig.redactedJdbcUrl("jdbc:mansart-test:x")).isEqualTo("jdbc:mansart-test:…");
    }

    @Test
    void aSubProtocolLongerThan32CharactersIsNotShown() {
        String longest = "a".repeat(32);
        assertThat(PoolConfig.redactedJdbcUrl("jdbc:" + longest + ":x")).isEqualTo("jdbc:" + longest + ":…");
        assertThat(PoolConfig.redactedJdbcUrl("jdbc:" + longest + "b:x")).isEqualTo("jdbc:…");
        assertThat(PoolConfig.redactedJdbcUrl("jdbc:" + "c".repeat(10_000) + ":x")).isEqualTo("jdbc:…");
    }

    @Test
    void aConfigurationWithoutPasswordSaysSo() {
        PoolConfig config = PoolConfig.builder().jdbcUrl("jdbc:h2:mem:" + HOST).username("app").build();
        assertThat(config.toString())
                .contains("jdbcUrl=jdbc:h2:…")
                .contains("password=null")
                .doesNotContain("****")
                .doesNotContain(HOST);
    }

    private static PoolConfig config(String url) {
        return PoolConfig.builder().jdbcUrl(url).username("app").password(PASSWORD).maxSize(1).build();
    }

    private static void assertNoSecretIn(Throwable failure) {
        List<String> messages = new ArrayList<>();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            messages.add(String.valueOf(t.getMessage()));
            for (Throwable suppressed : t.getSuppressed()) {
                messages.add(String.valueOf(suppressed.getMessage()));
            }
        }
        assertThat(messages).isNotEmpty().allSatisfy(message -> assertThat(message)
                .doesNotContain(PASSWORD)
                .doesNotContain(HOST));
    }

    private URLClassLoader loaderListing(Class<?> provider) throws IOException {
        Path file = services.resolve("META-INF/services/java.sql.Driver");
        Files.createDirectories(file.getParent());
        Files.write(file, List.of(provider.getName()));
        return new URLClassLoader(new URL[]{services.toUri().toURL()}, UrlInMessagesTest.class.getClassLoader());
    }

    /** Accepts the URLs of this test, then opens no connection: {@code connect} answers {@code null}. */
    public static class NoConnectionDriver implements Driver {
        @Override
        public Connection connect(String url, Properties info) {
            return null;
        }

        @Override
        public boolean acceptsURL(String url) {
            return url.contains(HOST);
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }
    }
}

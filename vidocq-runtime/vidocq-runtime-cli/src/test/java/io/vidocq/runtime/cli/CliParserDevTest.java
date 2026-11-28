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
package io.vidocq.runtime.cli;

import io.vidocq.runtime.cli.build.HttpsOptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CliParserDevTest {

    @Test
    void bareDevUsesDevProfileAndDefaultPort() {
        Command.Dev dev = assertInstanceOf(Command.Dev.class, CliParser.parse(new String[]{"dev"}));
        assertEquals(8080, dev.port());
        assertEquals("dev", dev.profile());
        assertFalse(dev.debug());
    }

    @Test
    void longProfileFlagIsParsed() {
        Command.Dev dev = (Command.Dev) CliParser.parse(new String[]{"dev", "--profile", "prod"});
        assertEquals("prod", dev.profile());
    }

    @Test
    void allDevOptionsCombine() {
        Command.Dev dev = (Command.Dev) CliParser.parse(
                new String[]{"dev", "-P", "test", "--port", "9090", "--debug"});
        assertEquals(9090, dev.port());
        assertEquals("test", dev.profile());
        assertTrue(dev.debug());
    }

    @Test
    void unknownDevOptionIsRejected() {
        CliException ex = assertThrows(CliException.class,
                () -> CliParser.parse(new String[]{"dev", "--bogus"}));
        assertTrue(ex.getMessage().contains("dev"));
    }

    /** Vidocq/vidocq#877. */
    @Test
    void theHttpsOptionsAreParsed() {
        Command.Dev dev = (Command.Dev) CliParser.parse(new String[]{"dev", "--https-port", "9443",
                "--tls-cert", "certs/dev.crt", "--tls-key", "certs/dev.key"});

        assertEquals(new HttpsOptions(9443, Path.of("certs/dev.crt"), Path.of("certs/dev.key"), false), dev.https());
        assertEquals(HttpsOptions.NONE, ((Command.Dev) CliParser.parse(new String[]{"dev"})).https());
    }

    @Test
    void theSelfSignedCertificateIsAskedForWithOrWithoutAPort() {
        assertEquals(new HttpsOptions(null, null, null, true),
                ((Command.Dev) CliParser.parse(new String[]{"dev", "--https-self-signed"})).https());
        assertEquals(new HttpsOptions(0, null, null, true), ((Command.Dev) CliParser.parse(
                new String[]{"dev", "--https-self-signed", "--https-port", "0"})).https());
    }

    @Test
    void theSelfSignedCertificateExcludesACertificateOfOnesOwn() {
        for (String option : List.of("--tls-cert", "--tls-key")) {
            CliException e = assertThrows(CliException.class,
                    () -> CliParser.parse(new String[]{"dev", "--https-self-signed", option, "file.pem"}));
            assertTrue(e.getMessage().contains("--https-self-signed"), e.getMessage());
        }
    }

    @Test
    void anHttpsPortOutOfRangeOrAPathWithACommaIsRefused() {
        for (String port : List.of("-1", "65536", "https")) {
            CliException e = assertThrows(CliException.class,
                    () -> CliParser.parse(new String[]{"dev", "--https-port", port}));
            assertTrue(e.getMessage().contains("--https-port"), e.getMessage());
        }
        CliException e = assertThrows(CliException.class,
                () -> CliParser.parse(new String[]{"dev", "--tls-cert", "a,b.crt"}));
        assertTrue(e.getMessage().contains("comma"), e.getMessage());
        assertThrows(CliException.class, () -> CliParser.parse(new String[]{"dev", "--tls-key"}));
    }

    @Test
    void devDefaultsMatchParserDefault() {
        assertEquals(Command.Dev.defaults(), CliParser.parse(new String[]{"dev"}));
    }

    /**
     * The runner publishes the listener port only when {@code --port} was typed: publishing the
     * default on every run would make the CLI silently outrank the project's own configuration
     * (Vidocq/chappe#7, where {@code vidocq.http.port} finally became a live key).
     */
    @Test
    void portIsMarkedExplicitOnlyWhenTyped() {
        assertFalse(((Command.Dev) CliParser.parse(new String[]{"dev"})).portExplicit());
        assertTrue(((Command.Dev) CliParser.parse(new String[]{"dev", "--port", "9090"})).portExplicit());
        assertTrue(((Command.Dev) CliParser.parse(new String[]{"dev", "-p", "8080"})).portExplicit(),
                "an explicit --port that happens to equal the default is still explicit");

        assertFalse(((Command.Start) CliParser.parse(new String[]{"run"})).portExplicit());
        assertTrue(((Command.Start) CliParser.parse(new String[]{"run", "--port", "9099"})).portExplicit());
    }
}

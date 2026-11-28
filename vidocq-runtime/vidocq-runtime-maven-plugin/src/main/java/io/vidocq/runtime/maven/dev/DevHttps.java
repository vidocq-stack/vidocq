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
package io.vidocq.runtime.maven.dev;

import io.vidocq.runtime.tooling.SelfSignedCertificate;

import org.apache.maven.plugin.MojoExecutionException;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * {@code vidocq.dev.httpsSelfSigned}: the HTTPS listener of the application in dev mode, on a self-signed
 * certificate for {@code localhost} the goal generates into the build output and hands to the application as
 * {@code vidocq.tls.cert} and {@code vidocq.tls.key}. Only this goal does it: the runtime has no such code, so a
 * packaged application cannot serve a certificate it made itself.
 */
final class DevHttps {

    static final String CERT_KEY = "vidocq.tls.cert";
    static final String KEY_KEY = "vidocq.tls.key";
    static final String KEY_STORE_KEY = "vidocq.tls.key-store";

    /** The directory of the certificate, in the build output: {@code mvn clean} removes it. */
    static final String DIRECTORY = "vidocq-dev/tls";

    private DevHttps() {}

    /**
     * Adds the certificate and the key to the system properties of the application, generating them when
     * {@code buildDir} holds none that is still valid.
     *
     * @param systemProperties the system properties of the child JVM, as built so far
     * @return the line to log: where the certificate is, and whether it was just made
     * @throws MojoExecutionException when the properties already give key material, or the files cannot be written
     */
    static String selfSigned(Map<String, String> systemProperties, Path buildDir) throws MojoExecutionException {
        for (String given : List.of(CERT_KEY, KEY_KEY, KEY_STORE_KEY)) {
            if (systemProperties.containsKey(given)) {
                throw new MojoExecutionException("vidocq.dev.httpsSelfSigned generates the certificate of the HTTPS"
                        + " listener, and " + given + " gives one: keep one of the two");
            }
        }
        Path directory = buildDir.resolve(DIRECTORY);
        SelfSignedCertificate.PemFiles files;
        try {
            files = SelfSignedCertificate.in(directory);
        } catch (UncheckedIOException e) {
            throw new MojoExecutionException(e.getMessage(), e);
        }
        systemProperties.put(CERT_KEY, files.certificate().toAbsolutePath().toString());
        systemProperties.put(KEY_KEY, files.key().toAbsolutePath().toString());
        return "dev: HTTPS on a self-signed certificate for localhost, " + (files.generated() ? "generated in "
                : "kept from ") + directory + " (no browser trusts it: accept it once)";
    }
}

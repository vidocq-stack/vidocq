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
package io.vidocq.runtime.cli.build;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The HTTPS options of {@code vidocq run} and {@code vidocq dev}: each one is a configuration key of the runtime,
 * handed to the application as a system property, which outranks the project's files.
 *
 * @param port       {@code --https-port}: {@code vidocq.https.port}; {@code null} when not typed
 * @param cert       {@code --tls-cert}: {@code vidocq.tls.cert}, the PEM certificate chain; {@code null} when not
 *                   typed
 * @param key        {@code --tls-key}: {@code vidocq.tls.key}, its PKCS#8 private key; {@code null} when not typed
 * @param selfSigned {@code --https-self-signed}, of {@code vidocq dev} alone: the goal generates a certificate for
 *                   {@code localhost} and serves it
 */
public record HttpsOptions(Integer port, Path cert, Path key, boolean selfSigned) {

    /** No HTTPS option typed: the project's own configuration decides. */
    public static final HttpsOptions NONE = new HttpsOptions(null, null, null, false);

    static final String PORT_KEY = "vidocq.https.port";
    static final String CERT_KEY = "vidocq.tls.cert";
    static final String KEY_KEY = "vidocq.tls.key";

    /**
     * The {@code key=value} system properties of the options typed, the files as absolute paths: the application
     * runs in the project's directory, wherever the command was typed from.
     */
    List<String> systemProperties() {
        List<String> properties = new ArrayList<>();
        if (port != null) {
            properties.add(PORT_KEY + "=" + port);
        }
        if (cert != null) {
            properties.add(CERT_KEY + "=" + cert.toAbsolutePath());
        }
        if (key != null) {
            properties.add(KEY_KEY + "=" + key.toAbsolutePath());
        }
        return properties;
    }
}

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
package io.vidocq.jakartaee.foy.internal.security;

import io.vidocq.jakartaee.foy.spi.security.AccessControl;
import io.vidocq.jakartaee.foy.spi.security.IdentityStore;
import io.vidocq.jakartaee.foy.spi.security.RequestAuthentication;

import java.util.function.IntSupplier;

/**
 * Container-side security settings of a deployment, chosen by the embedder.
 *
 * @param identityStore          user base behind BASIC, FORM and {@code login()}; {@code null} means
 *                               {@link IdentityStore#none()}
 * @param confidentialPort       HTTPS port a CONFIDENTIAL/INTEGRAL constraint redirects a plain request
 *                               to; {@code -1}: such a request gets 403
 * @param rotateSessionIdOnLogin whether a successful login changes the session id
 * @param requestAuthentication  runtime that takes over the authentication of every request (a Jakarta
 *                               Authentication implementation); {@code null}: the container's own mechanisms
 * @param accessControl         runtime that decides the access to every resource (a Jakarta Authorization
 *                               implementation); {@code null}: the security constraints decide
 * @param confidentialPortSource asked for the HTTPS port at each plain request, instead of
 *                               {@code confidentialPort}: the port of a listener known once it is bound;
 *                               {@code null}: {@code confidentialPort} is the port
 */
public record SecuritySettings(IdentityStore identityStore, int confidentialPort, boolean rotateSessionIdOnLogin,
                               RequestAuthentication requestAuthentication, AccessControl accessControl,
                               IntSupplier confidentialPortSource) {

    public static final SecuritySettings DEFAULTS = new SecuritySettings(IdentityStore.none(), -1, true, null, null);

    public SecuritySettings(IdentityStore identityStore, int confidentialPort, boolean rotateSessionIdOnLogin) {
        this(identityStore, confidentialPort, rotateSessionIdOnLogin, null, null);
    }

    public SecuritySettings(IdentityStore identityStore, int confidentialPort, boolean rotateSessionIdOnLogin,
                            RequestAuthentication requestAuthentication) {
        this(identityStore, confidentialPort, rotateSessionIdOnLogin, requestAuthentication, null);
    }

    public SecuritySettings(IdentityStore identityStore, int confidentialPort, boolean rotateSessionIdOnLogin,
                            RequestAuthentication requestAuthentication, AccessControl accessControl) {
        this(identityStore, confidentialPort, rotateSessionIdOnLogin, requestAuthentication, accessControl, null);
    }

    public SecuritySettings {
        if (identityStore == null) identityStore = IdentityStore.none();
        checkConfidentialPort(confidentialPort);
    }

    /**
     * The HTTPS port a plain request under a CONFIDENTIAL/INTEGRAL constraint is redirected to, now: what
     * {@code confidentialPortSource} answers when there is one, else {@code confidentialPort}.
     *
     * @return the port, or {@code -1} when there is none, or the source answered something that is no TCP port:
     *         the request gets 403
     */
    public int redirectPort() {
        if (confidentialPortSource == null) {
            return confidentialPort;
        }
        int port = confidentialPortSource.getAsInt();
        return port < 1 || port > 65_535 ? -1 : port;
    }

    /**
     * Rejects anything but {@code -1} or a TCP port.
     *
     * @throws IllegalArgumentException when {@code port} is neither
     */
    public static int checkConfidentialPort(int port) {
        if (port != -1 && (port < 1 || port > 65_535)) {
            throw new IllegalArgumentException("confidentialPort must be -1 or a TCP port: " + port);
        }
        return port;
    }

    public SecuritySettings withIdentityStore(IdentityStore s) {
        return new SecuritySettings(s, confidentialPort, rotateSessionIdOnLogin, requestAuthentication, accessControl,
                confidentialPortSource);
    }

    /** A fixed port, which replaces a source set before. */
    public SecuritySettings withConfidentialPort(int port) {
        return new SecuritySettings(identityStore, port, rotateSessionIdOnLogin, requestAuthentication, accessControl);
    }

    /** A source asked at each plain request, which replaces a fixed port set before; {@code null} removes it. */
    public SecuritySettings withConfidentialPortSource(IntSupplier source) {
        return new SecuritySettings(identityStore, -1, rotateSessionIdOnLogin, requestAuthentication, accessControl,
                source);
    }

    public SecuritySettings withRotateSessionIdOnLogin(boolean rotate) {
        return new SecuritySettings(identityStore, confidentialPort, rotate, requestAuthentication, accessControl,
                confidentialPortSource);
    }

    public SecuritySettings withRequestAuthentication(RequestAuthentication hook) {
        return new SecuritySettings(identityStore, confidentialPort, rotateSessionIdOnLogin, hook, accessControl,
                confidentialPortSource);
    }

    public SecuritySettings withAccessControl(AccessControl control) {
        return new SecuritySettings(identityStore, confidentialPort, rotateSessionIdOnLogin, requestAuthentication,
                control, confidentialPortSource);
    }
}

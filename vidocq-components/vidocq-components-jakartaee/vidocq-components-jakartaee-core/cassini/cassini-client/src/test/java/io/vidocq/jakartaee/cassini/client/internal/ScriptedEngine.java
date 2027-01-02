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
package io.vidocq.jakartaee.cassini.client.internal;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import java.nio.ByteBuffer;

/**
 * A client engine that answers what it is told: its results carry the handshake status and the byte counts set on it,
 * and it never reports {@code FINISHED} unless told to. Nothing is encrypted.
 */
final class ScriptedEngine extends SSLEngine {

    private final SSLSession session;
    SSLEngineResult.HandshakeStatus status = SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING;
    int applicationBytes;

    ScriptedEngine(String host, int port, SSLSession session) {
        super(host, port);
        this.session = session;
    }

    @Override
    public SSLEngineResult wrap(ByteBuffer[] srcs, int offset, int length, ByteBuffer dst) {
        return new SSLEngineResult(SSLEngineResult.Status.OK, status, applicationBytes, 0);
    }

    @Override
    public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer[] dsts, int offset, int length) {
        return new SSLEngineResult(SSLEngineResult.Status.OK, status, 0, applicationBytes);
    }

    @Override public boolean getUseClientMode() { return true; }
    @Override public SSLSession getSession() { return session; }
    @Override public Runnable getDelegatedTask() { return null; }
    @Override public void closeOutbound() { /* nothing to close */ }
    @Override public void closeInbound() throws SSLException { /* nothing to close */ }
    @Override public boolean isInboundDone() { return false; }
    @Override public boolean isOutboundDone() { return false; }
    @Override public String[] getSupportedCipherSuites() { return new String[0]; }
    @Override public String[] getEnabledCipherSuites() { return new String[0]; }
    @Override public void setEnabledCipherSuites(String[] suites) { /* fixed */ }
    @Override public String[] getSupportedProtocols() { return new String[0]; }
    @Override public String[] getEnabledProtocols() { return new String[0]; }
    @Override public void setEnabledProtocols(String[] protocols) { /* fixed */ }
    @Override public void beginHandshake() { /* scripted */ }
    @Override public SSLEngineResult.HandshakeStatus getHandshakeStatus() { return status; }
    @Override public void setUseClientMode(boolean mode) { /* always a client */ }
    @Override public void setNeedClientAuth(boolean need) { /* fixed */ }
    @Override public boolean getNeedClientAuth() { return false; }
    @Override public void setWantClientAuth(boolean want) { /* fixed */ }
    @Override public boolean getWantClientAuth() { return false; }
    @Override public void setEnableSessionCreation(boolean flag) { /* fixed */ }
    @Override public boolean getEnableSessionCreation() { return true; }
}

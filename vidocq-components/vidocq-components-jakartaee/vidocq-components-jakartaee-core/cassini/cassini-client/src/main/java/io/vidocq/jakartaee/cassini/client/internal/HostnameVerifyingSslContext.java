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

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.KeyManagementException;
import java.security.Principal;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.function.BiFunction;

/**
 * What makes a {@link HostnameVerifier} ({@code ClientBuilder.hostnameVerifier}) replace the JDK's hostname check,
 * which the JDK {@link java.net.http.HttpClient} has no API for.
 *
 * <p>The {@code HttpClient} always asks its engines for the {@code HTTPS} endpoint identification and applies it
 * itself. The engines of a context made here drop that request, so the JDK check does not run; the verifier runs
 * instead, and a verifier that answers {@code false} fails the connection with an {@link SSLHandshakeException}, one
 * that answers {@code true} accepts a host the certificate does not name. The certificate chain is still validated by
 * the delegate's trust managers.</p>
 *
 * <p>Where the client builds its own trust managers (a trust store, or the JDK's default ones), the verifier is called
 * from a {@link #verifying(TrustManager[], HostnameVerifier) delegating trust manager} during the handshake, in
 * {@code checkServerTrusted} with the engine: whatever handshake status the engine reports, no connection is made
 * before the verifier accepted the host. An {@link SSLContext} a caller supplies holds trust managers nobody can reach;
 * its engines call the verifier themselves, as soon as the handshake has finished, and before any application byte is
 * written or read, the handshake status they report notwithstanding.</p>
 *
 * <p>Only engines are covered (the {@code HttpClient} path); the socket factories of the delegate are handed out
 * unchanged.</p>
 */
final class HostnameVerifyingSslContext {

    private HostnameVerifyingSslContext() { }

    /**
     * {@code delegate}, with its client engines verified by {@code verifier}: the engine calls it itself, before any
     * application byte (the trust managers of {@code delegate} are out of reach).
     */
    static SSLContext wrap(SSLContext delegate, HostnameVerifier verifier) {
        return wrap(delegate, verifier, true);
    }

    /**
     * {@code delegate}, whose client engines drop the JDK's endpoint identification, because {@code verifier} replaces
     * it.
     *
     * @param verifyInEngine whether the engines call the verifier themselves: {@code false} when the trust managers of
     *                       {@code delegate} are {@link #verifying} ones, which call it during the handshake
     */
    static SSLContext wrap(SSLContext delegate, HostnameVerifier verifier, boolean verifyInEngine) {
        return new SSLContext(new Spi(delegate, verifier, verifyInEngine), delegate.getProvider(),
                delegate.getProtocol()) { };
    }

    /**
     * {@code trustManagers}, each X.509 one wrapped so that {@code verifier} is called from its
     * {@code checkServerTrusted} with the engine, during the handshake, once the chain is validated.
     */
    static TrustManager[] verifying(TrustManager[] trustManagers, HostnameVerifier verifier) {
        TrustManager[] wrapped = trustManagers.clone();
        for (int i = 0; i < wrapped.length; i++) {
            if (wrapped[i] instanceof X509TrustManager x509) wrapped[i] = new VerifyingTrustManager(x509, verifier);
        }
        return wrapped;
    }

    private static final class Spi extends SSLContextSpi {

        private final SSLContext delegate;
        private final HostnameVerifier verifier;
        private final boolean verifyInEngine;

        Spi(SSLContext delegate, HostnameVerifier verifier, boolean verifyInEngine) {
            this.delegate = delegate;
            this.verifier = verifier;
            this.verifyInEngine = verifyInEngine;
        }

        @Override
        protected void engineInit(KeyManager[] km, TrustManager[] tm, SecureRandom random) throws KeyManagementException {
            throw new KeyManagementException("The wrapped SSLContext is already initialised");
        }

        @Override protected SSLSocketFactory engineGetSocketFactory() { return delegate.getSocketFactory(); }
        @Override protected SSLServerSocketFactory engineGetServerSocketFactory() { return delegate.getServerSocketFactory(); }
        @Override protected SSLEngine engineCreateSSLEngine() { return new VerifyingEngine(delegate.createSSLEngine(), verifier, verifyInEngine); }
        @Override protected SSLEngine engineCreateSSLEngine(String host, int port) {
            return new VerifyingEngine(delegate.createSSLEngine(host, port), verifier, verifyInEngine);
        }
        @Override protected SSLSessionContext engineGetServerSessionContext() { return delegate.getServerSessionContext(); }
        @Override protected SSLSessionContext engineGetClientSessionContext() { return delegate.getClientSessionContext(); }
        @Override protected SSLParameters engineGetDefaultSSLParameters() { return delegate.getDefaultSSLParameters(); }
        @Override protected SSLParameters engineGetSupportedSSLParameters() { return delegate.getSupportedSSLParameters(); }
    }

    /**
     * Delegates to a real engine, drops the JDK's endpoint identification and, when {@code verifyInEngine}, checks the
     * hostname itself: once its client handshake has finished, and in any case before an application byte goes through,
     * whatever handshake status the engine reports (a handshake that ends without a {@code FINISHED} result is no
     * handshake that is not checked).
     */
    private static final class VerifyingEngine extends SSLEngine {

        private final SSLEngine delegate;
        private final HostnameVerifier verifier;
        private final boolean verifyInEngine;
        private volatile boolean verified;

        VerifyingEngine(SSLEngine delegate, HostnameVerifier verifier, boolean verifyInEngine) {
            super(delegate.getPeerHost(), delegate.getPeerPort());
            this.delegate = delegate;
            this.verifier = verifier;
            this.verifyInEngine = verifyInEngine;
        }

        /** @param applicationBytes the application bytes {@code result} consumed (wrap) or produced (unwrap) */
        private SSLEngineResult verify(SSLEngineResult result, int applicationBytes) throws SSLException {
            if (verifyInEngine && !verified && delegate.getUseClientMode()
                    && (result.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.FINISHED
                            || applicationBytes > 0)) {
                String host = delegate.getPeerHost();
                SSLSession session = delegate.getSession();
                if (host == null || !verifier.verify(host, session)) {
                    delegate.closeOutbound();
                    throw new SSLHandshakeException("The hostname verifier rejected the host " + host);
                }
                verified = true;
            }
            return result;
        }

        @Override
        public SSLEngineResult wrap(ByteBuffer[] srcs, int offset, int length, ByteBuffer dst) throws SSLException {
            SSLEngineResult result = delegate.wrap(srcs, offset, length, dst);
            return verify(result, result.bytesConsumed());
        }

        @Override
        public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer[] dsts, int offset, int length) throws SSLException {
            SSLEngineResult result = delegate.unwrap(src, dsts, offset, length);
            return verify(result, result.bytesProduced());
        }

        /** The JDK's own endpoint identification is replaced by the verifier: it must not be requested. */
        @Override
        public void setSSLParameters(SSLParameters params) {
            if (params != null) params.setEndpointIdentificationAlgorithm(null);
            delegate.setSSLParameters(params);
        }

        @Override public SSLParameters getSSLParameters() { return delegate.getSSLParameters(); }
        @Override public String getPeerHost() { return delegate.getPeerHost(); }
        @Override public int getPeerPort() { return delegate.getPeerPort(); }
        @Override public Runnable getDelegatedTask() { return delegate.getDelegatedTask(); }
        @Override public void closeInbound() throws SSLException { delegate.closeInbound(); }
        @Override public boolean isInboundDone() { return delegate.isInboundDone(); }
        @Override public void closeOutbound() { delegate.closeOutbound(); }
        @Override public boolean isOutboundDone() { return delegate.isOutboundDone(); }
        @Override public String[] getSupportedCipherSuites() { return delegate.getSupportedCipherSuites(); }
        @Override public String[] getEnabledCipherSuites() { return delegate.getEnabledCipherSuites(); }
        @Override public void setEnabledCipherSuites(String[] suites) { delegate.setEnabledCipherSuites(suites); }
        @Override public String[] getSupportedProtocols() { return delegate.getSupportedProtocols(); }
        @Override public String[] getEnabledProtocols() { return delegate.getEnabledProtocols(); }
        @Override public void setEnabledProtocols(String[] protocols) { delegate.setEnabledProtocols(protocols); }
        @Override public SSLSession getSession() { return delegate.getSession(); }
        @Override public SSLSession getHandshakeSession() { return delegate.getHandshakeSession(); }
        @Override public void beginHandshake() throws SSLException { delegate.beginHandshake(); }
        @Override public SSLEngineResult.HandshakeStatus getHandshakeStatus() { return delegate.getHandshakeStatus(); }
        @Override public void setUseClientMode(boolean mode) { delegate.setUseClientMode(mode); }
        @Override public boolean getUseClientMode() { return delegate.getUseClientMode(); }
        @Override public void setNeedClientAuth(boolean need) { delegate.setNeedClientAuth(need); }
        @Override public boolean getNeedClientAuth() { return delegate.getNeedClientAuth(); }
        @Override public void setWantClientAuth(boolean want) { delegate.setWantClientAuth(want); }
        @Override public boolean getWantClientAuth() { return delegate.getWantClientAuth(); }
        @Override public void setEnableSessionCreation(boolean flag) { delegate.setEnableSessionCreation(flag); }
        @Override public boolean getEnableSessionCreation() { return delegate.getEnableSessionCreation(); }
        @Override public String getApplicationProtocol() { return delegate.getApplicationProtocol(); }
        @Override public String getHandshakeApplicationProtocol() { return delegate.getHandshakeApplicationProtocol(); }

        @Override
        public void setHandshakeApplicationProtocolSelector(BiFunction<SSLEngine, List<String>, String> selector) {
            delegate.setHandshakeApplicationProtocolSelector(selector == null ? null
                    : (engine, protocols) -> selector.apply(this, protocols));
        }

        @Override
        public BiFunction<SSLEngine, List<String>, String> getHandshakeApplicationProtocolSelector() {
            return delegate.getHandshakeApplicationProtocolSelector();
        }
    }

    /**
     * Validates the chain with the delegate, then asks the verifier about the host of the connection: in
     * {@code checkServerTrusted} with the engine, which the JDK calls during the handshake whatever status the engine
     * then reports. A connection whose host is unknown, or that is checked without an engine or a socket, is refused.
     */
    private static final class VerifyingTrustManager extends X509ExtendedTrustManager {

        private final X509TrustManager delegate;
        private final HostnameVerifier verifier;

        VerifyingTrustManager(X509TrustManager delegate, HostnameVerifier verifier) {
            this.delegate = delegate;
            this.verifier = verifier;
        }

        private void verify(X509Certificate[] chain, String host, SSLSession handshake) throws CertificateException {
            if (host == null || !verifier.verify(host, new ChainSession(handshake, chain, host))) {
                throw new CertificateException("The hostname verifier rejected the host " + host);
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            if (delegate instanceof X509ExtendedTrustManager extended) {
                extended.checkServerTrusted(chain, authType, engine);
            } else {
                delegate.checkServerTrusted(chain, authType);
            }
            verify(chain, engine.getPeerHost(), engine.getHandshakeSession());
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            if (delegate instanceof X509ExtendedTrustManager extended) {
                extended.checkServerTrusted(chain, authType, socket);
            } else {
                delegate.checkServerTrusted(chain, authType);
            }
            if (socket instanceof SSLSocket ssl) {
                SSLSession handshake = ssl.getHandshakeSession();
                verify(chain, hostOf(ssl, handshake), handshake);
            } else {
                throw new CertificateException("The host of a connection that is no SSL socket cannot be verified");
            }
        }

        private static String hostOf(SSLSocket socket, SSLSession handshake) {
            if (handshake != null && handshake.getPeerHost() != null) return handshake.getPeerHost();
            return socket.getInetAddress() == null ? null : socket.getInetAddress().getHostName();
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("The host of a connection without an engine or a socket cannot be verified");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            if (delegate instanceof X509ExtendedTrustManager extended) {
                extended.checkClientTrusted(chain, authType, engine);
            } else {
                delegate.checkClientTrusted(chain, authType);
            }
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            if (delegate instanceof X509ExtendedTrustManager extended) {
                extended.checkClientTrusted(chain, authType, socket);
            } else {
                delegate.checkClientTrusted(chain, authType);
            }
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            delegate.checkClientTrusted(chain, authType);
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return delegate.getAcceptedIssuers();
        }
    }

    /**
     * The session a verifier sees during the handshake: the peer certificates are the chain just validated (the
     * handshake session does not hold them yet); everything else is the handshake session's, when there is one.
     */
    private static final class ChainSession implements SSLSession {

        private final SSLSession session;
        private final X509Certificate[] chain;
        private final String host;

        ChainSession(SSLSession session, X509Certificate[] chain, String host) {
            this.session = session;
            this.chain = chain.clone();
            this.host = host;
        }

        @Override public Certificate[] getPeerCertificates() { return chain.clone(); }
        @Override public Principal getPeerPrincipal() { return chain[0].getSubjectX500Principal(); }
        @Override public String getPeerHost() { return host; }
        @Override public int getPeerPort() { return session == null ? -1 : session.getPeerPort(); }
        @Override public byte[] getId() { return session == null ? new byte[0] : session.getId(); }
        @Override public SSLSessionContext getSessionContext() { return session == null ? null : session.getSessionContext(); }
        @Override public long getCreationTime() { return session == null ? 0 : session.getCreationTime(); }
        @Override public long getLastAccessedTime() { return session == null ? 0 : session.getLastAccessedTime(); }
        @Override public void invalidate() { if (session != null) session.invalidate(); }
        @Override public boolean isValid() { return session != null && session.isValid(); }
        @Override public void putValue(String name, Object value) { if (session != null) session.putValue(name, value); }
        @Override public Object getValue(String name) { return session == null ? null : session.getValue(name); }
        @Override public void removeValue(String name) { if (session != null) session.removeValue(name); }
        @Override public String[] getValueNames() { return session == null ? new String[0] : session.getValueNames(); }
        @Override public Certificate[] getLocalCertificates() { return session == null ? null : session.getLocalCertificates(); }
        @Override public Principal getLocalPrincipal() { return session == null ? null : session.getLocalPrincipal(); }
        @Override public String getCipherSuite() { return session == null ? null : session.getCipherSuite(); }
        @Override public String getProtocol() { return session == null ? null : session.getProtocol(); }
        @Override public int getPacketBufferSize() { return session == null ? 0 : session.getPacketBufferSize(); }
        @Override public int getApplicationBufferSize() { return session == null ? 0 : session.getApplicationBufferSize(); }
    }
}

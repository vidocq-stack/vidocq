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

import io.vidocq.jakartaee.cassini.client.support.TlsTestServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The client's {@code HostnameVerifier} runs during the handshake, from a trust manager that wraps the client's own
 * ({@code checkServerTrusted} with the engine), whatever handshake status the engine reports; a context a caller
 * supplies has engines that call it before any application byte. Both fail closed.
 */
class HostnameVerifierHandshakeTest {

    private static final String HOST = "example.test";
    private static X509Certificate certificate;

    @BeforeAll
    static void aCertificate(@TempDir Path dir) throws Exception {
        try (TlsTestServer server = new TlsTestServer(dir, false)) {
            certificate = (X509Certificate) server.keyStore().getCertificate("test");
        }
    }

    /** The calls a trust manager of the test receives. */
    private static final class Recording extends X509ExtendedTrustManager {
        final List<String> calls = new ArrayList<>();
        CertificateException failure;

        private void note(String call) throws CertificateException {
            calls.add(call);
            if (failure != null) throw failure;
        }

        @Override public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException { note("server engine"); }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException { note("server socket"); }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException { note("server"); }
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException { note("client engine"); }
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException { note("client socket"); }
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException { note("client"); }
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[] {certificate}; }
    }

    /** A trust manager that is no extended one. */
    private static final class Plain implements X509TrustManager {
        final List<String> calls = new ArrayList<>();
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { calls.add("server"); }
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { calls.add("client"); }
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }

    private static X509ExtendedTrustManager verifying(TrustManager delegate, HostnameVerifier verifier) {
        return (X509ExtendedTrustManager) HostnameVerifyingSslContext.verifying(new TrustManager[] {delegate}, verifier)[0];
    }

    private static SSLEngine engine(String host) throws Exception {
        SSLEngine engine = SSLContext.getDefault().createSSLEngine(host, 443);
        engine.setUseClientMode(true);
        return engine;
    }

    private X509Certificate[] chain() { return new X509Certificate[] {certificate}; }

    @Test
    void theVerifierRunsInCheckServerTrustedAfterTheChainCheck() throws Exception {
        Recording trust = new Recording();
        List<String> seen = new ArrayList<>();
        HostnameVerifier verifier = (host, session) -> {
            seen.add(host + " after " + trust.calls);
            try {
                assertSame(certificate, session.getPeerCertificates()[0]);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            assertEquals(certificate.getSubjectX500Principal(), principalOf(session));
            assertEquals(HOST, session.getPeerHost());
            return true;
        };

        verifying(trust, verifier).checkServerTrusted(chain(), "RSA", engine(HOST));

        assertEquals(List.of(HOST + " after [server engine]"), seen);
    }

    private static java.security.Principal principalOf(SSLSession session) {
        try {
            return session.getPeerPrincipal();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void aVerifierThatRefusesTheHostFailsTheHandshake() throws Exception {
        X509ExtendedTrustManager trust = verifying(new Recording(), (host, session) -> false);
        SSLEngine engine = engine(HOST);
        X509Certificate[] chain = chain();

        CertificateException failure = assertThrows(CertificateException.class,
                () -> trust.checkServerTrusted(chain, "RSA", engine));

        assertTrue(failure.getMessage().contains(HOST), failure.getMessage());
    }

    @Test
    void aChainTheDelegateRefusesNeverReachesTheVerifier() throws Exception {
        Recording delegate = new Recording();
        delegate.failure = new CertificateException("untrusted");
        AtomicInteger asked = new AtomicInteger();
        X509ExtendedTrustManager trust = verifying(delegate, (host, session) -> asked.incrementAndGet() > 0);
        SSLEngine engine = engine(HOST);
        X509Certificate[] chain = chain();

        assertThrows(CertificateException.class, () -> trust.checkServerTrusted(chain, "RSA", engine));

        assertEquals(0, asked.get());
    }

    @Test
    void aConnectionWithoutAHostIsRefused() throws Exception {
        AtomicInteger asked = new AtomicInteger();
        X509ExtendedTrustManager trust = verifying(new Recording(), (host, session) -> asked.incrementAndGet() > 0);
        SSLEngine anonymous = SSLContext.getDefault().createSSLEngine();
        X509Certificate[] chain = chain();

        assertThrows(CertificateException.class, () -> trust.checkServerTrusted(chain, "RSA", anonymous));

        assertEquals(0, asked.get());
    }

    @Test
    void aCheckWithoutAnEngineOrASocketIsRefused() {
        X509ExtendedTrustManager trust = verifying(new Recording(), (host, session) -> true);
        X509Certificate[] chain = chain();

        assertThrows(CertificateException.class, () -> trust.checkServerTrusted(chain, "RSA"));
    }

    @Test
    void aSocketIsVerifiedByItsHandshakeSessionOrItsAddress() throws Exception {
        List<String> hosts = new ArrayList<>();
        Recording delegate = new Recording();
        X509ExtendedTrustManager trust = verifying(delegate, (host, session) -> hosts.add(host));
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Socket socket = SSLContext.getDefault().getSocketFactory()
                     .createSocket(InetAddress.getLoopbackAddress(), listener.getLocalPort())) {
            trust.checkServerTrusted(chain(), "RSA", socket);

            assertEquals(1, hosts.size());
            assertEquals(List.of("server socket"), delegate.calls);
        }
        try (Socket plain = new Socket()) {
            X509Certificate[] chain = chain();
            assertThrows(CertificateException.class, () -> trust.checkServerTrusted(chain, "RSA", plain));
        }
    }

    @Test
    void anUnconnectedSocketHasNoHostToVerify() throws Exception {
        X509ExtendedTrustManager trust = verifying(new Recording(), (host, session) -> true);
        X509Certificate[] chain = chain();
        try (SSLSocket unconnected = (SSLSocket) SSLContext.getDefault().getSocketFactory().createSocket()) {
            assertThrows(CertificateException.class, () -> trust.checkServerTrusted(chain, "RSA", unconnected));
        }
    }

    @Test
    void theClientSideAndTheIssuersGoToTheDelegate() throws Exception {
        Recording delegate = new Recording();
        X509ExtendedTrustManager trust = verifying(delegate, (host, session) -> false);
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Socket socket = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort())) {
            trust.checkClientTrusted(chain(), "RSA", engine(HOST));
            trust.checkClientTrusted(chain(), "RSA", socket);
            trust.checkClientTrusted(chain(), "RSA");
        }
        assertEquals(List.of("client engine", "client socket", "client"), delegate.calls);
        assertArrayEquals(new X509Certificate[] {certificate}, trust.getAcceptedIssuers());
    }

    @Test
    void aTrustManagerThatIsNoExtendedOneIsWrappedToo() throws Exception {
        Plain delegate = new Plain();
        X509ExtendedTrustManager trust = verifying(delegate, (host, session) -> true);
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Socket socket = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort())) {
            trust.checkServerTrusted(chain(), "RSA", engine(HOST));
            trust.checkClientTrusted(chain(), "RSA", engine(HOST));
            trust.checkClientTrusted(chain(), "RSA", socket);
            assertThrows(CertificateException.class, () -> trust.checkServerTrusted(chain(), "RSA", socket));
        }
        assertEquals(List.of("server", "client", "client", "server"), delegate.calls);
    }

    @Test
    void aTrustManagerThatIsNoX509OneIsLeftAlone() {
        TrustManager other = new TrustManager() { };

        assertSame(other, HostnameVerifyingSslContext.verifying(new TrustManager[] {other}, (h, s) -> true)[0]);
    }

    @Test
    void theSessionThePeerSeesHoldsTheChainAndNothingElseWithoutAHandshakeSession() throws Exception {
        List<SSLSession> sessions = new ArrayList<>();
        verifying(new Recording(), (host, session) -> sessions.add(session)).checkServerTrusted(chain(), "RSA", engine(HOST));
        SSLSession session = sessions.get(0);

        assertEquals(-1, session.getPeerPort());
        assertEquals(0, session.getId().length);
        assertNull(session.getSessionContext());
        assertEquals(0, session.getCreationTime());
        assertEquals(0, session.getLastAccessedTime());
        assertTrue(!session.isValid());
        assertEquals(0, session.getValueNames().length);
        assertNull(session.getValue("a"));
        session.putValue("a", 1);
        session.removeValue("a");
        session.invalidate();
        assertNull(session.getLocalCertificates());
        assertNull(session.getLocalPrincipal());
        assertNull(session.getCipherSuite());
        assertNull(session.getProtocol());
        assertEquals(0, session.getPacketBufferSize());
        assertEquals(0, session.getApplicationBufferSize());
    }

    // ---- the context of a caller: the engines call the verifier themselves, fail closed ----

    private static SSLContext contextOf(ScriptedEngine engine) throws Exception {
        SSLContext real = SSLContext.getDefault();
        SSLContextSpi spi = new SSLContextSpi() {
            @Override protected void engineInit(javax.net.ssl.KeyManager[] km, TrustManager[] tm, java.security.SecureRandom random) { /* already initialised */ }
            @Override protected SSLSocketFactory engineGetSocketFactory() { return real.getSocketFactory(); }
            @Override protected SSLServerSocketFactory engineGetServerSocketFactory() { return real.getServerSocketFactory(); }
            @Override protected SSLEngine engineCreateSSLEngine() { return engine; }
            @Override protected SSLEngine engineCreateSSLEngine(String host, int port) { return engine; }
            @Override protected SSLSessionContext engineGetServerSessionContext() { return real.getServerSessionContext(); }
            @Override protected SSLSessionContext engineGetClientSessionContext() { return real.getClientSessionContext(); }
        };
        return new SSLContext(spi, real.getProvider(), real.getProtocol()) { };
    }

    private static SSLSession nullSession() throws Exception {
        return SSLContext.getDefault().createSSLEngine().getSession();
    }

    @Test
    void anEngineThatNeverReportsFinishedStillVerifiesBeforeApplicationBytesAreWritten() throws Exception {
        ScriptedEngine scripted = new ScriptedEngine(HOST, 443, nullSession());
        List<String> hosts = new ArrayList<>();
        SSLEngine engine = HostnameVerifyingSslContext.wrap(contextOf(scripted), (host, session) -> {
                    hosts.add(host);
                    return false;
                })
                .createSSLEngine(HOST, 443);
        scripted.applicationBytes = 5;
        ByteBuffer[] request = {ByteBuffer.wrap(new byte[5])};
        ByteBuffer wire = ByteBuffer.allocate(64);

        SSLHandshakeException failure = assertThrows(SSLHandshakeException.class, () -> engine.wrap(request, wire));

        assertTrue(failure.getMessage().contains(HOST), failure.getMessage());
        assertEquals(List.of(HOST), hosts);
    }

    @Test
    void anEngineThatNeverReportsFinishedStillVerifiesBeforeApplicationBytesAreRead() throws Exception {
        ScriptedEngine scripted = new ScriptedEngine(HOST, 443, nullSession());
        SSLEngine engine = HostnameVerifyingSslContext.wrap(contextOf(scripted), (host, session) -> false)
                .createSSLEngine(HOST, 443);
        scripted.applicationBytes = 5;
        ByteBuffer wire = ByteBuffer.allocate(64);
        ByteBuffer[] response = {ByteBuffer.allocate(64)};

        assertThrows(SSLHandshakeException.class, () -> engine.unwrap(wire, response));
    }

    @Test
    void anEngineThatReportsFinishedIsVerifiedOnceAndThenLeftAlone() throws Exception {
        ScriptedEngine scripted = new ScriptedEngine(HOST, 443, nullSession());
        AtomicInteger asked = new AtomicInteger();
        SSLEngine engine = HostnameVerifyingSslContext.wrap(contextOf(scripted),
                (host, session) -> asked.incrementAndGet() > 0).createSSLEngine(HOST, 443);
        ByteBuffer[] none = {ByteBuffer.allocate(0)};
        ByteBuffer wire = ByteBuffer.allocate(64);

        engine.wrap(none, wire);
        assertEquals(0, asked.get(), "no verdict during the handshake");
        scripted.status = SSLEngineResult.HandshakeStatus.FINISHED;
        assertEquals(SSLEngineResult.HandshakeStatus.FINISHED, engine.wrap(none, wire).getHandshakeStatus());
        scripted.status = SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING;
        scripted.applicationBytes = 3;
        engine.wrap(new ByteBuffer[] {ByteBuffer.wrap(new byte[3])}, wire);

        assertEquals(1, asked.get());
    }

    @Test
    void anEngineWhoseTrustManagerVerifiedDoesNotVerifyAgainButStillDropsTheJdkCheck() throws Exception {
        ScriptedEngine scripted = new ScriptedEngine(HOST, 443, nullSession());
        AtomicInteger asked = new AtomicInteger();
        SSLEngine engine = HostnameVerifyingSslContext.wrap(contextOf(scripted),
                (host, session) -> asked.incrementAndGet() < 0, false).createSSLEngine(HOST, 443);
        scripted.status = SSLEngineResult.HandshakeStatus.FINISHED;
        scripted.applicationBytes = 3;
        engine.wrap(new ByteBuffer[] {ByteBuffer.wrap(new byte[3])}, ByteBuffer.allocate(64));

        assertEquals(0, asked.get());
        SSLParameters parameters = new SSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        engine.setSSLParameters(parameters);
        assertNull(parameters.getEndpointIdentificationAlgorithm(), "the verifier replaces the JDK's own check");
    }
}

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
package io.vidocq.runtime.cli.update;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code vidocq update} installs a release only when its archive carries an OpenPGP signature of the release key the
 * CLI pins. The signatures are made here with a key generated for the test, plus two made by GnuPG with the
 * release keys, the current one and the revoked one; nothing reaches the network.
 */
class ReleaseSignatureTest {

    private static final int SHA256 = 8;
    private static final int SHA512 = 10;
    private static final int EDDSA_LEGACY = 22;
    private static final int BINARY_DOCUMENT = 0x00;

    private static final byte[] DATA = "the archive".getBytes(StandardCharsets.US_ASCII);

    private final KeyPair key = generate();
    private final List<ReleaseSignature.TrustedKey> trusted = List.of(trust(key));

    @TempDir
    Path dir;

    // ---- the real release key ----------------------------------------------------------------------------------

    /** The pom of 0.5.0, signed by GnuPG with the current release key. */
    @Test
    void aFileSignedWithTheReleaseKeyVerifiesAgainstThePinnedOne() throws IOException {
        Path pom = Files.write(dir.resolve("pom"), resource("vidocq-runtime-cli-0.5.0.pom"));
        String asc = new String(resource("vidocq-runtime-cli-0.5.0.pom.current-key.asc"), StandardCharsets.US_ASCII);

        assertDoesNotThrow(() -> ReleaseSignature.verify(pom, asc, ReleaseSignature.RELEASE_KEYS));
    }

    @Test
    void aFileSignedWithTheReleaseKeyThenChangedByOneByteIsRefused() throws IOException {
        byte[] bytes = resource("vidocq-runtime-cli-0.5.0.pom");
        bytes[bytes.length / 2] ^= 1;
        Path pom = Files.write(dir.resolve("pom"), bytes);
        String asc = new String(resource("vidocq-runtime-cli-0.5.0.pom.current-key.asc"), StandardCharsets.US_ASCII);

        assertNotSignedByTheReleaseKey(pom, asc);
    }

    /**
     * The former release key was stolen on 2026-12-24 and revoked. The CLI reads no key server, so it refuses every
     * signature of that key, the genuine ones too: here the {@code .asc} Maven Central serves for 0.5.0.
     */
    @Test
    void aSignatureOfTheRevokedReleaseKeyIsRefused() throws IOException {
        Path pom = Files.write(dir.resolve("pom"), resource("vidocq-runtime-cli-0.5.0.pom"));
        String asc = new String(resource("vidocq-runtime-cli-0.5.0.pom.asc"), StandardCharsets.US_ASCII);

        assertNotSignedByTheReleaseKey(pom, asc);
    }

    private static void assertNotSignedByTheReleaseKey(Path file, String asc) {
        IOException refused = assertThrows(IOException.class,
                () -> ReleaseSignature.verify(file, asc, ReleaseSignature.RELEASE_KEYS));
        assertTrue(refused.getMessage().contains("not signed by the Vidocq release key"), refused.getMessage());
    }

    /** The fingerprint the CLI prints and the documentation gives is the one of the key material it pins. */
    @Test
    void thePinnedFingerprintIsTheOneOfThePinnedKey() {
        ReleaseSignature.TrustedKey pinned = ReleaseSignature.RELEASE_KEYS.getFirst();
        byte[] raw = HexFormat.of().parseHex(pinned.ed25519());
        // A version 4 EdDSA key packet: version, creation time, algorithm, curve OID, the key as a 263-bit MPI.
        ByteBuffer body = ByteBuffer.allocate(1 + 4 + 1 + 10 + 2 + 1 + 32)
                .put((byte) 4).putInt(1_798_504_079).put((byte) EDDSA_LEGACY)
                .put(HexFormat.of().parseHex("092B06010401DA470F01")).putShort((short) 263).put((byte) 0x40).put(raw);
        byte[] fingerprint = sha1(ByteBuffer.allocate(3 + body.capacity())
                .put((byte) 0x99).putShort((short) body.capacity()).put(body.array()).array());

        assertEquals(HexFormat.of().withUpperCase().formatHex(fingerprint), pinned.fingerprint());
        assertEquals("5D56B5A942BEA8A712281903BD9D3DE367A4F3A1", pinned.fingerprint());
    }

    // ---- signatures made in the test ---------------------------------------------------------------------------

    @Test
    void aSha256SignatureOfTheTrustedKeyIsAccepted() throws IOException {
        Path file = Files.write(dir.resolve("f"), DATA);

        assertDoesNotThrow(() -> ReleaseSignature.verify(file, sign(key, DATA, SHA256), trusted));
    }

    /** The releases before 0.4.0 were signed with SHA-512. */
    @Test
    void aSha512SignatureOfTheTrustedKeyIsAccepted() throws IOException {
        Path file = Files.write(dir.resolve("f"), DATA);

        assertDoesNotThrow(() -> ReleaseSignature.verify(file, sign(key, DATA, SHA512), trusted));
    }

    @Test
    void aSignatureOfAnotherKeyIsRefused() throws IOException {
        Path file = Files.write(dir.resolve("f"), DATA);
        String other = sign(generate(), DATA, SHA256);

        IOException refused = assertThrows(IOException.class, () -> ReleaseSignature.verify(file, other, trusted));
        assertTrue(refused.getMessage().contains("not signed by the Vidocq release key"), refused.getMessage());
    }

    @Test
    void aSignatureOfOtherBytesIsRefused() throws IOException {
        Path file = Files.write(dir.resolve("f"), DATA);
        String signature = sign(key, "another archive".getBytes(StandardCharsets.US_ASCII), SHA256);

        assertThrows(IOException.class, () -> ReleaseSignature.verify(file, signature, trusted));
    }

    @Test
    void aSignatureThatIsNotOfABinaryDocumentIsRefused() throws IOException {
        Path file = Files.write(dir.resolve("f"), DATA);
        String text = packet(key, DATA, SHA256, 0x01, EDDSA_LEGACY, new byte[0]);

        assertThrows(IOException.class, () -> ReleaseSignature.verify(file, text, trusted));
    }

    @Test
    void anotherPublicKeyAlgorithmIsRefused() throws IOException {
        Path file = Files.write(dir.resolve("f"), DATA);
        String rsa = packet(key, DATA, SHA256, BINARY_DOCUMENT, 1, new byte[0]);

        assertThrows(IOException.class, () -> ReleaseSignature.verify(file, rsa, trusted));
    }

    /** A critical subpacket the verifier does not know must not be ignored (RFC 9580, 5.2.3.7). */
    @Test
    void anUnknownCriticalSubpacketIsRefused() throws IOException {
        Path file = Files.write(dir.resolve("f"), DATA);
        String critical = packet(key, DATA, SHA256, BINARY_DOCUMENT, EDDSA_LEGACY,
                new byte[] {2, (byte) (0x80 | 101), 0});

        assertThrows(IOException.class, () -> ReleaseSignature.verify(file, critical, trusted));
    }

    @Test
    void somethingThatIsNotASignatureIsRefused() throws IOException {
        Path file = Files.write(dir.resolve("f"), DATA);

        assertThrows(IOException.class, () -> ReleaseSignature.verify(file, "<html>not found</html>", trusted));
        assertThrows(IOException.class, () -> ReleaseSignature.verify(file,
                "-----BEGIN PGP SIGNATURE-----\n\nAAAA\n-----END PGP SIGNATURE-----\n", trusted));
    }

    /** Armor header lines, the old packet format and every length encoding of a packet are read. */
    @Test
    void everyPacketLengthEncodingAndArmorHeadersAreRead() throws IOException {
        Path file = Files.write(dir.resolve("f"), DATA);
        byte[] body = body(key, DATA, SHA256, BINARY_DOCUMENT, EDDSA_LEGACY, new byte[0]);
        int n = body.length;
        List<byte[]> headers = List.of(
                new byte[] {(byte) 0x88, (byte) n},
                new byte[] {(byte) 0x89, (byte) (n >> 8), (byte) n},
                new byte[] {(byte) 0x8a, 0, 0, (byte) (n >> 8), (byte) n},
                new byte[] {(byte) 0xc2, (byte) 255, 0, 0, (byte) (n >> 8), (byte) n});
        for (byte[] header : headers) {
            String armored = armor(concat(header, body)).replace("-----\n\n", "-----\nVersion: test\nComment: x\n\n");
            assertDoesNotThrow(() -> ReleaseSignature.verify(file, armored, trusted));
        }
        // A two-octet new-format length, and a two-octet subpacket length, both of at least 192.
        byte[] padding = new byte[200];
        int length = padding.length - 2 - 192; // the subpacket length counts its type and data, not itself
        padding[0] = (byte) ((length >> 8) + 192);
        padding[1] = (byte) length;
        padding[2] = 20; // a notation, not critical
        byte[] longBody = body(key, DATA, SHA256, BINARY_DOCUMENT, EDDSA_LEGACY, padding);
        int m = longBody.length - 192;
        String twoOctets = armor(concat(new byte[] {(byte) 0xc2, (byte) ((m >> 8) + 192), (byte) m}, longBody));
        assertDoesNotThrow(() -> ReleaseSignature.verify(file, twoOctets, trusted));
    }

    @Test
    void aMalformedPacketIsRefused() throws IOException {
        Path file = Files.write(dir.resolve("f"), DATA);
        byte[] body = body(key, DATA, SHA256, BINARY_DOCUMENT, EDDSA_LEGACY, new byte[0]);
        byte[] truncated = Arrays.copyOf(body, 20);
        byte[] longMpi = Arrays.copyOf(body, body.length);
        // The first MPI starts after the hashed subpackets, the unhashed ones and the two octets of the digest.
        int mpi = 6 + (((body[4] & 0xff) << 8) | (body[5] & 0xff));
        mpi += 2 + (((body[mpi] & 0xff) << 8) | (body[mpi + 1] & 0xff)) + 2;
        longMpi[mpi] = 2; // 512 bits or more: more than 32 octets
        List<byte[]> packets = List.of(
                concat(new byte[] {(byte) 0xc2, (byte) body.length}, truncated),        // longer than what follows
                concat(new byte[] {(byte) 0xc2, (byte) truncated.length}, truncated),   // a body cut short
                concat(new byte[] {(byte) 0xc6, (byte) body.length}, body),             // a public key packet
                concat(new byte[] {(byte) 0xc2, (byte) 0xe0}, body),                    // a partial length
                concat(new byte[] {(byte) 0x8b}, body),                                 // an indeterminate length
                newFormat(longMpi),
                new byte[0]);
        for (int i = 0; i < packets.size(); i++) {
            String armored = armor(packets.get(i));
            assertThrows(IOException.class, () -> ReleaseSignature.verify(file, armored, trusted), "packet " + i);
        }
        assertThrows(IOException.class, () -> ReleaseSignature.verify(file,
                "-----BEGIN PGP SIGNATURE-----\n\n%%%\n-----END PGP SIGNATURE-----\n", trusted));
    }

    // ---- the download ------------------------------------------------------------------------------------------

    private static final String ZIP = "/io/vidocq/runtime/vidocq-runtime-cli/0.6.0/vidocq-runtime-cli-0.6.0-cli.zip";

    private final Map<String, byte[]> files = new ConcurrentHashMap<>();
    private HttpServer server;
    private String base;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = files.get(exchange.getRequestURI().getPath());
            if (body == null) {
                exchange.sendResponseHeaders(404, -1);
            } else {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        files.put(ZIP, DATA);
        files.put(ZIP + ".sha1", HexFormat.of().formatHex(sha1(DATA)).getBytes(StandardCharsets.US_ASCII));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void aSignedReleaseIsKept() throws IOException {
        files.put(ZIP + ".asc", sign(key, DATA, SHA256).getBytes(StandardCharsets.US_ASCII));
        Path zip = dir.resolve("download.zip");

        try (HttpDownloads http = new HttpDownloads()) {
            http.downloadSigned(base + ZIP, zip, trusted);
        }

        assertTrue(Files.isRegularFile(zip));
    }

    /** A mirror that serves an archive and a checksum of its own still has no signature of the release key. */
    @Test
    void aReleaseWithoutSignatureIsRefusedAndDeleted() {
        Path zip = dir.resolve("download.zip");

        IOException refused = assertThrows(IOException.class, () -> {
            try (HttpDownloads http = new HttpDownloads()) {
                http.downloadSigned(base + ZIP, zip, trusted);
            }
        });

        assertTrue(refused.getMessage().contains("no signature"), refused.getMessage());
        assertFalse(Files.exists(zip));
    }

    @Test
    void aReleaseSignedByAnotherKeyIsRefusedAndDeleted() {
        files.put(ZIP + ".asc", sign(generate(), DATA, SHA256).getBytes(StandardCharsets.US_ASCII));
        Path zip = dir.resolve("download.zip");

        assertThrows(IOException.class, () -> {
            try (HttpDownloads http = new HttpDownloads()) {
                http.downloadSigned(base + ZIP, zip, trusted);
            }
        });

        assertFalse(Files.exists(zip));
    }

    // ---- an OpenPGP signer, just enough for the test -----------------------------------------------------------

    private static String sign(KeyPair key, byte[] data, int hash) {
        return packet(key, data, hash, BINARY_DOCUMENT, EDDSA_LEGACY, new byte[0]);
    }

    /**
     * An armored version 4 signature packet of {@code data}, made as GnuPG makes one with an Ed25519 key: creation
     * time and issuer fingerprint hashed, issuer key id not, then the two halves of the Ed25519 signature of the
     * digest as MPIs. {@code extra} is appended to the hashed subpackets.
     */
    private static String packet(KeyPair key, byte[] data, int hash, int type, int algorithm, byte[] extra) {
        return armor(newFormat(body(key, data, hash, type, algorithm, extra)));
    }

    /** The body of a signature packet of {@code data}, as {@link #packet} describes it. */
    private static byte[] body(KeyPair key, byte[] data, int hash, int type, int algorithm, byte[] extra) {
        ByteArrayOutputStream hashed = new ByteArrayOutputStream();
        hashed.writeBytes(new byte[] {5, 2, 0x6b, 0x0f, 0x4f, 0x1d});
        hashed.write(22);
        hashed.write(33);
        hashed.write(4);
        hashed.writeBytes(new byte[20]);
        hashed.writeBytes(extra);
        byte[] subpackets = hashed.toByteArray();

        ByteArrayOutputStream head = new ByteArrayOutputStream();
        head.writeBytes(new byte[] {4, (byte) type, (byte) algorithm, (byte) hash});
        head.write(subpackets.length >> 8);
        head.write(subpackets.length);
        head.writeBytes(subpackets);
        byte[] signed = head.toByteArray();

        byte[] digest;
        byte[] halves;
        try {
            MessageDigest md = MessageDigest.getInstance(hash == SHA512 ? "SHA-512" : "SHA-256");
            md.update(data);
            md.update(signed);
            md.update(ByteBuffer.allocate(6).put((byte) 4).put((byte) 0xff).putInt(signed.length).array());
            digest = md.digest();
            Signature ed = Signature.getInstance("Ed25519");
            ed.initSign(key.getPrivate());
            ed.update(digest);
            halves = ed.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(signed);
        body.writeBytes(new byte[] {0, 10, 9, 16});
        body.writeBytes(new byte[8]);
        body.write(digest[0]);
        body.write(digest[1]);
        mpi(body, Arrays.copyOfRange(halves, 0, 32));
        mpi(body, Arrays.copyOfRange(halves, 32, 64));
        return body.toByteArray();
    }

    /** A new-format packet, tag 2, its length on one octet. */
    private static byte[] newFormat(byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xc0 | 2);
        out.write(body.length);
        out.writeBytes(body);
        return out.toByteArray();
    }

    /** {@code header}, then {@code body}. */
    private static byte[] concat(byte[] header, byte[] body) {
        byte[] out = Arrays.copyOf(header, header.length + body.length);
        System.arraycopy(body, 0, out, header.length, body.length);
        return out;
    }

    private static String armor(byte[] packets) {
        return "-----BEGIN PGP SIGNATURE-----\n\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(packets)
                + "\n-----END PGP SIGNATURE-----\n";
    }

    /** An MPI: its length in bits, then its octets without the leading zeros. */
    private static void mpi(ByteArrayOutputStream out, byte[] value) {
        int start = 0;
        while (start < value.length - 1 && value[start] == 0) {
            start++;
        }
        int bits = (value.length - start - 1) * 8 + (32 - Integer.numberOfLeadingZeros(value[start] & 0xff));
        out.write(bits >> 8);
        out.write(bits);
        out.write(value, start, value.length - start);
    }

    private static KeyPair generate() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The raw key is the last 32 octets of its X.509 encoding. */
    private static ReleaseSignature.TrustedKey trust(KeyPair key) {
        byte[] encoded = key.getPublic().getEncoded();
        return new ReleaseSignature.TrustedKey("TEST",
                HexFormat.of().formatHex(Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length)));
    }

    private static byte[] sha1(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-1").digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = ReleaseSignatureTest.class.getResourceAsStream(name)) {
            if (in == null) {
                throw new IOException("no test resource " + name);
            }
            return in.readAllBytes();
        }
    }
}

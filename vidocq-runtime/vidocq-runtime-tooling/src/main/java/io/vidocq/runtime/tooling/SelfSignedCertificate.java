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
package io.vidocq.runtime.tooling;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;

/**
 * A self-signed certificate for {@code localhost}, for the HTTPS listener of the dev mode
 * ({@code vidocq dev --https-self-signed}, {@code mvn vidocq:dev -Dvidocq.dev.httpsSelfSigned}).
 *
 * <p>The JDK creates key pairs and signs, but has no public API that builds a certificate: {@code keytool} is a
 * command of a full JDK, and {@code sun.security.x509} is internal. So the X.509 structure (RFC 5280) is encoded
 * here, in DER, for this one certificate: version 3, an EC P-256 key signed with ECDSA and SHA-256, the subject
 * {@code CN=localhost} that is also the issuer, and the subject alternative names {@code localhost},
 * {@code 127.0.0.1} and {@code ::1}. It is no certificate authority, and serves a TLS server only.
 *
 * <p>This class belongs to the build tools: no module of the runtime holds it, so a packaged application cannot
 * generate a certificate. No browser trusts the certificate; it is for the developer's own machine.
 */
public final class SelfSignedCertificate {

    /** How long a generated certificate is valid. */
    static final Duration VALIDITY = Duration.ofDays(365);
    /** A certificate with less than this left is replaced: a dev session does not expire in the developer's hands. */
    static final Duration RENEW_BEFORE = Duration.ofDays(30);

    static final String CERTIFICATE_FILE = "localhost-cert.pem";
    static final String KEY_FILE = "localhost-key.pem";

    private static final int SEQUENCE = 0x30;
    private static final int SET = 0x31;
    private static final int INTEGER = 0x02;
    private static final int BIT_STRING = 0x03;
    private static final int OCTET_STRING = 0x04;
    private static final int OBJECT_IDENTIFIER = 0x06;
    private static final int UTF8_STRING = 0x0c;
    private static final int UTC_TIME = 0x17;
    private static final int GENERALIZED_TIME = 0x18;
    private static final int BOOLEAN = 0x01;
    /** {@code [0] EXPLICIT}, the version of a TBSCertificate. */
    private static final int CONTEXT_0_CONSTRUCTED = 0xa0;
    /** {@code [3] EXPLICIT}, the extensions of a TBSCertificate. */
    private static final int CONTEXT_3_CONSTRUCTED = 0xa3;
    /** {@code [2] IMPLICIT IA5String}, a dNSName of a GeneralName. */
    private static final int DNS_NAME = 0x82;
    /** {@code [7] IMPLICIT OCTET STRING}, an iPAddress of a GeneralName. */
    private static final int IP_ADDRESS = 0x87;

    /** RFC 5280 §4.1.2.5: a date up to 2049 is a UTCTime, a later one a GeneralizedTime. */
    private static final int FIRST_GENERALIZED_YEAR = 2050;
    private static final DateTimeFormatter UTC_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter GENERALIZED_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'").withZone(ZoneOffset.UTC);

    private static final byte[] ECDSA_WITH_SHA256 = oid(1, 2, 840, 10045, 4, 3, 2);
    private static final byte[] COMMON_NAME = oid(2, 5, 4, 3);
    private static final byte[] ORGANIZATION = oid(2, 5, 4, 10);
    private static final byte[] KEY_USAGE = oid(2, 5, 29, 15);
    private static final byte[] SUBJECT_ALT_NAME = oid(2, 5, 29, 17);
    private static final byte[] BASIC_CONSTRAINTS = oid(2, 5, 29, 19);
    private static final byte[] EXT_KEY_USAGE = oid(2, 5, 29, 37);
    private static final byte[] SERVER_AUTH = oid(1, 3, 6, 1, 5, 5, 7, 3, 1);

    private static final SecureRandom RANDOM = new SecureRandom();

    private static final byte[] TRUE = {(byte) 0xff};
    private static final byte[] LOOPBACK_V4 = {127, 0, 0, 1};
    private static final byte[] LOOPBACK_V6 = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1};

    /**
     * The PEM files of a certificate and its key.
     *
     * @param certificate the certificate, what {@code vidocq.tls.cert} takes
     * @param key         its PKCS#8 private key, not encrypted, what {@code vidocq.tls.key} takes
     * @param generated   {@code false} when the files were there and still valid
     */
    public record PemFiles(Path certificate, Path key, boolean generated) {}

    private SelfSignedCertificate() {}

    /**
     * The certificate of {@code directory}, generated when it is not there, cannot be read, or expires within
     * thirty days: a browser that was told to accept it keeps accepting it from one dev session to the next.
     *
     * @param directory where the two files are kept, created when missing; a directory of the build output
     * @throws UncheckedIOException when the files cannot be written
     */
    public static PemFiles in(Path directory) {
        return in(directory, Clock.systemUTC());
    }

    static PemFiles in(Path directory, Clock clock) {
        Path certificate = directory.resolve(CERTIFICATE_FILE);
        Path key = directory.resolve(KEY_FILE);
        Instant now = clock.instant();
        if (Files.isRegularFile(key) && validBetween(certificate, now, now.plus(RENEW_BEFORE))) {
            return new PemFiles(certificate, key, false);
        }
        try {
            KeyPair keys = keyPair();
            // A minute back: the clock of a browser in a container or a VM may be a little behind.
            byte[] der = encode(keys, now.minus(1, ChronoUnit.MINUTES), now.plus(VALIDITY));
            Files.createDirectories(directory);
            writeOwnerOnly(key, pem("PRIVATE KEY", keys.getPrivate().getEncoded()));
            Files.writeString(certificate, pem("CERTIFICATE", der), StandardCharsets.US_ASCII);
            return new PemFiles(certificate, key, true);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write the self-signed certificate into " + directory, e);
        }
    }

    /** Whether {@code file} holds a certificate that is valid at {@code now} and still at {@code until}. */
    private static boolean validBetween(Path file, Instant now, Instant until) {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try (InputStream in = new ByteArrayInputStream(Files.readAllBytes(file))) {
            X509Certificate certificate =
                    (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
            certificate.checkValidity(Date.from(now));
            certificate.checkValidity(Date.from(until));
            return true;
        } catch (IOException | GeneralSecurityException _) {
            return false; // unreadable or expired: replaced
        }
    }

    static KeyPair keyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("the JDK has no EC P-256 key pair generator", e);
        }
    }

    /**
     * The DER encoding of the certificate of {@code keys}, signed with its own private key.
     *
     * @param keys an EC key pair
     */
    static byte[] encode(KeyPair keys, Instant notBefore, Instant notAfter) {
        byte[] algorithm = der(SEQUENCE, der(OBJECT_IDENTIFIER, ECDSA_WITH_SHA256));
        byte[] name = der(SEQUENCE,
                attribute(ORGANIZATION, "Vidocq dev mode"),
                attribute(COMMON_NAME, "localhost"));
        byte[] tbsCertificate = der(SEQUENCE,
                der(CONTEXT_0_CONSTRUCTED, der(INTEGER, new byte[] {2})), // v3
                der(INTEGER, serialNumber()),
                algorithm,
                name, // issuer
                der(SEQUENCE, time(notBefore), time(notAfter)),
                name, // subject: self-signed
                keys.getPublic().getEncoded(), // already a SubjectPublicKeyInfo
                der(CONTEXT_3_CONSTRUCTED, der(SEQUENCE,
                        extension(BASIC_CONSTRAINTS, true, der(SEQUENCE)), // not a CA
                        extension(KEY_USAGE, true, der(BIT_STRING, new byte[] {7, (byte) 0x80})), // digitalSignature
                        extension(EXT_KEY_USAGE, false, der(SEQUENCE, der(OBJECT_IDENTIFIER, SERVER_AUTH))),
                        extension(SUBJECT_ALT_NAME, false, der(SEQUENCE,
                                der(DNS_NAME, "localhost".getBytes(StandardCharsets.US_ASCII)),
                                der(IP_ADDRESS, LOOPBACK_V4),
                                der(IP_ADDRESS, LOOPBACK_V6))))));
        byte[] signature;
        try {
            Signature signer = Signature.getInstance("SHA256withECDSA");
            signer.initSign(keys.getPrivate());
            signer.update(tbsCertificate);
            signature = signer.sign(); // the DER ECDSA-Sig-Value the certificate carries
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("cannot sign the self-signed certificate", e);
        }
        return der(SEQUENCE, tbsCertificate, algorithm, der(BIT_STRING, concat(new byte[] {0}, signature)));
    }

    /** A positive serial number of sixteen random bytes (RFC 5280 §4.1.2.2: at most twenty, never negative). */
    private static byte[] serialNumber() {
        byte[] serial = new byte[16];
        RANDOM.nextBytes(serial);
        serial[0] = (byte) ((serial[0] & 0x3f) | 0x40); // positive, and no leading zero byte to trim
        return serial;
    }

    /** One RelativeDistinguishedName: {@code SET { SEQUENCE { type, UTF8String value } }}. */
    private static byte[] attribute(byte[] type, String value) {
        return der(SET, der(SEQUENCE, der(OBJECT_IDENTIFIER, type),
                der(UTF8_STRING, value.getBytes(StandardCharsets.UTF_8))));
    }

    /** One Extension: {@code SEQUENCE { extnID, critical DEFAULT FALSE, OCTET STRING { value } }}. */
    private static byte[] extension(byte[] id, boolean critical, byte[] value) {
        byte[] oid = der(OBJECT_IDENTIFIER, id);
        byte[] wrapped = der(OCTET_STRING, value);
        return critical ? der(SEQUENCE, oid, der(BOOLEAN, TRUE), wrapped) : der(SEQUENCE, oid, wrapped);
    }

    static byte[] time(Instant instant) {
        boolean generalized = instant.atZone(ZoneOffset.UTC).getYear() >= FIRST_GENERALIZED_YEAR;
        String text = (generalized ? GENERALIZED_TIME_FORMAT : UTC_TIME_FORMAT).format(instant);
        return der(generalized ? GENERALIZED_TIME : UTC_TIME, text.getBytes(StandardCharsets.US_ASCII));
    }

    /** The content of an OBJECT IDENTIFIER: the first two arcs in one byte, the others in base 128. */
    static byte[] oid(int... arcs) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(arcs[0] * 40 + arcs[1]);
        for (int i = 2; i < arcs.length; i++) {
            int arc = arcs[i];
            int shift = 28;
            while (shift > 0 && (arc >>> shift) == 0) {
                shift -= 7;
            }
            for (; shift > 0; shift -= 7) {
                out.write(0x80 | ((arc >>> shift) & 0x7f));
            }
            out.write(arc & 0x7f);
        }
        return out.toByteArray();
    }

    /** One DER element: the tag, the length in its shortest form, then the parts one after the other. */
    static byte[] der(int tag, byte[]... parts) {
        byte[] content = concat(parts);
        ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 6);
        out.write(tag);
        int length = content.length;
        if (length < 0x80) {
            out.write(length);
        } else {
            int bytes = (32 - Integer.numberOfLeadingZeros(length) + 7) / 8;
            out.write(0x80 | bytes);
            for (int i = bytes - 1; i >= 0; i--) {
                out.write(length >>> (8 * i));
            }
        }
        out.writeBytes(content);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }

    /** Writes the private key for its owner alone where the file system has POSIX permissions. */
    private static void writeOwnerOnly(Path file, String content) throws IOException {
        Files.deleteIfExists(file);
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException _) {
            Files.createFile(file); // no POSIX permissions (Windows): the build output of the user's own project
        }
        Files.writeString(file, content, StandardCharsets.US_ASCII);
    }
}

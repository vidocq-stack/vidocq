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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.BufferUnderflowException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Checks the OpenPGP signature a release publishes next to a file ({@code <file>.asc}) against the release keys this
 * CLI pins, with the JDK alone.
 *
 * <p>It reads only what the releases are signed with: a version 4 signature of a binary document by an Ed25519 key
 * (public key algorithm 22, the one GnuPG makes), over SHA-256, SHA-384 or SHA-512. Anything else is refused.</p>
 *
 * <p>The keys are pinned here, in the CLI: a repository or a mirror that serves another archive cannot serve a
 * signature of a pinned key for it. A new release key is added to {@link #RELEASE_KEYS} in a release signed with the
 * current one, before any release is signed with the new key. A stolen key is replaced at once instead: the CLIs that
 * pin it must be installed again.</p>
 */
final class ReleaseSignature {

    /**
     * A key a release may be signed with.
     *
     * @param fingerprint the OpenPGP version 4 fingerprint of the key, for the messages and the documentation
     * @param ed25519     the 32 octets of the Ed25519 public key, in hexadecimal
     */
    record TrustedKey(String fingerprint, String ed25519) {}

    /**
     * The signing subkey of the Vidocq releases, published on keys.openpgp.org with its primary key
     * EA4EB7E25B1013EB3366FEE30795A127F7FC67F1. The former key, E0EF05543AFF7A006939691D78018B89CC9D6D31, was stolen
     * and revoked in December 2026: never pin it again.
     */
    static final List<TrustedKey> RELEASE_KEYS = List.of(new TrustedKey("5D56B5A942BEA8A712281903BD9D3DE367A4F3A1",
            "1e75ee837f18a1b3d75fe00f562fd77d4ef1ab49ae59f4bf27e1071ac8dde5b2"));

    private static final String BEGIN = "-----BEGIN PGP SIGNATURE-----";
    private static final String END = "-----END PGP SIGNATURE-----";
    private static final int SIGNATURE_PACKET = 2;
    private static final int BINARY_DOCUMENT = 0x00;
    private static final int EDDSA_LEGACY = 22;
    private static final Map<Integer, String> DIGESTS = Map.of(8, "SHA-256", 9, "SHA-384", 10, "SHA-512");
    /** Signature creation time, issuer key id, issuer fingerprint: what the verifier may meet marked critical. */
    private static final Set<Integer> KNOWN_SUBPACKETS = Set.of(2, 16, 33);
    /** The DER prefix of an Ed25519 SubjectPublicKeyInfo, before the 32 octets of the key. */
    private static final byte[] X509_ED25519 = HexFormat.of().parseHex("302a300506032b6570032100");

    private ReleaseSignature() {}

    /**
     * Refuses {@code file} unless {@code armored} holds a signature of it by one of {@code keys}.
     *
     * @throws IOException when the signature cannot be read, is of a kind this verifier does not accept, or is not
     *                     a signature of {@code file} by one of {@code keys}
     */
    static void verify(Path file, String armored, List<TrustedKey> keys) throws IOException {
        for (byte[] body : signaturePackets(dearmor(armored))) {
            if (verifies(file, body, keys)) {
                return;
            }
        }
        throw new IOException(file.getFileName() + " is not signed by the Vidocq release key "
                + keys.stream().map(TrustedKey::fingerprint).toList() + ": it is refused.");
    }

    /** The octets of an ASCII-armored signature, its header lines and its checksum line left out. */
    private static byte[] dearmor(String armored) throws IOException {
        int begin = armored.indexOf(BEGIN);
        int end = armored.indexOf(END);
        if (begin < 0 || end < begin) {
            throw new IOException("Not an OpenPGP signature: no " + BEGIN + " block.");
        }
        List<String> lines = armored.substring(begin + BEGIN.length(), end).strip().lines().toList();
        int i = 0;
        while (i < lines.size() && lines.get(i).contains(": ")) {
            i++; // a header line, such as Version: or Comment:
        }
        StringBuilder base64 = new StringBuilder();
        for (; i < lines.size(); i++) {
            String line = lines.get(i).strip();
            if (line.length() == 5 && line.startsWith("=")) {
                break; // the CRC-24 line closes the data; the signature itself guards the octets
            }
            base64.append(line);
        }
        try {
            return Base64.getDecoder().decode(base64.toString());
        } catch (IllegalArgumentException e) {
            throw new IOException("Not an OpenPGP signature: " + e.getMessage(), e);
        }
    }

    /** The bodies of the signature packets in {@code octets}, which must hold nothing else (RFC 9580, 4.2). */
    private static List<byte[]> signaturePackets(byte[] octets) throws IOException {
        List<byte[]> bodies = new ArrayList<>();
        ByteBuffer in = ByteBuffer.wrap(octets);
        try {
            while (in.hasRemaining()) {
                int header = in.get() & 0xff;
                if ((header & 0x80) == 0) {
                    throw new IOException("Not an OpenPGP packet.");
                }
                int tag;
                int length;
                if ((header & 0x40) != 0) {
                    tag = header & 0x3f;
                    length = newFormatLength(in);
                } else {
                    tag = (header >> 2) & 0x0f;
                    length = switch (header & 3) {
                        case 0 -> in.get() & 0xff;
                        case 1 -> in.getShort() & 0xffff;
                        case 2 -> in.getInt();
                        default -> throw new IOException("An OpenPGP packet of indeterminate length is refused.");
                    };
                }
                if (tag != SIGNATURE_PACKET || length < 0 || length > in.remaining()) {
                    throw new IOException("Not an OpenPGP signature packet.");
                }
                byte[] body = new byte[length];
                in.get(body);
                bodies.add(body);
            }
        } catch (BufferUnderflowException e) {
            throw new IOException("A truncated OpenPGP signature.", e);
        }
        if (bodies.isEmpty()) {
            throw new IOException("Not an OpenPGP signature: no packet.");
        }
        return bodies;
    }

    /** One-, two- or five-octet lengths; a partial body length is refused. */
    private static int newFormatLength(ByteBuffer in) throws IOException {
        int first = in.get() & 0xff;
        if (first < 192) {
            return first;
        }
        if (first < 224) {
            return ((first - 192) << 8) + (in.get() & 0xff) + 192;
        }
        if (first == 255) {
            return in.getInt();
        }
        throw new IOException("An OpenPGP packet of partial length is refused.");
    }

    /** Whether the signature packet {@code body} is a signature of {@code file} by one of {@code keys}. */
    private static boolean verifies(Path file, byte[] body, List<TrustedKey> keys) throws IOException {
        ByteBuffer in = ByteBuffer.wrap(body);
        try {
            int version = in.get() & 0xff;
            int type = in.get() & 0xff;
            int algorithm = in.get() & 0xff;
            String digestName = DIGESTS.get(in.get() & 0xff);
            if (version != 4 || type != BINARY_DOCUMENT || algorithm != EDDSA_LEGACY || digestName == null) {
                throw new IOException("Only a version 4 Ed25519 signature of a binary document over SHA-2 is accepted.");
            }
            int hashedLength = in.getShort() & 0xffff;
            checkSubpackets(in.slice(in.position(), hashedLength));
            in.position(in.position() + hashedLength);
            int unhashedLength = in.getShort() & 0xffff;
            in.position(in.position() + unhashedLength);
            byte[] left16 = {in.get(), in.get()};
            byte[] ed25519 = new byte[64];
            mpi(in, ed25519, 0);
            mpi(in, ed25519, 32);

            int signedLength = 6 + hashedLength;
            MessageDigest digest = MessageDigest.getInstance(digestName);
            try (InputStream data = new DigestInputStream(Files.newInputStream(file), digest)) {
                data.transferTo(OutputStream.nullOutputStream());
            }
            digest.update(body, 0, signedLength);
            digest.update(ByteBuffer.allocate(6).put((byte) 4).put((byte) 0xff).putInt(signedLength).array());
            byte[] hash = digest.digest();
            if (hash[0] != left16[0] || hash[1] != left16[1]) {
                return false;
            }
            for (TrustedKey key : keys) {
                Signature verifier = Signature.getInstance("Ed25519");
                verifier.initVerify(publicKey(key));
                verifier.update(hash);
                if (verifier.verify(ed25519)) {
                    return true;
                }
            }
            return false;
        } catch (BufferUnderflowException | IndexOutOfBoundsException e) {
            throw new IOException("A truncated OpenPGP signature.", e);
        } catch (GeneralSecurityException e) {
            throw new IOException("The OpenPGP signature cannot be checked: " + e.getMessage(), e);
        }
    }

    /** Refuses a critical subpacket this verifier does not know, as RFC 9580 (5.2.3.7) requires. */
    private static void checkSubpackets(ByteBuffer in) throws IOException {
        while (in.hasRemaining()) {
            int first = in.get() & 0xff;
            int length;
            if (first < 192) {
                length = first;
            } else if (first < 255) {
                length = ((first - 192) << 8) + (in.get() & 0xff) + 192;
            } else {
                length = in.getInt();
            }
            if (length < 1 || length > in.remaining()) {
                throw new IOException("A malformed OpenPGP signature subpacket.");
            }
            int type = in.get() & 0xff;
            if ((type & 0x80) != 0 && !KNOWN_SUBPACKETS.contains(type & 0x7f)) {
                throw new IOException("An unknown critical OpenPGP signature subpacket " + (type & 0x7f) + ".");
            }
            in.position(in.position() + length - 1);
        }
    }

    /** One half of an Ed25519 signature: an MPI of at most 32 octets, put back to 32 with its leading zeros. */
    private static void mpi(ByteBuffer in, byte[] into, int offset) throws IOException {
        int octets = ((in.getShort() & 0xffff) + 7) / 8;
        if (octets > 32) {
            throw new IOException("Not an Ed25519 signature.");
        }
        in.get(into, offset + 32 - octets, octets);
    }

    private static PublicKey publicKey(TrustedKey key) throws GeneralSecurityException {
        byte[] raw = HexFormat.of().parseHex(key.ed25519());
        byte[] encoded = new byte[X509_ED25519.length + raw.length];
        System.arraycopy(X509_ED25519, 0, encoded, 0, X509_ED25519.length);
        System.arraycopy(raw, 0, encoded, X509_ED25519.length, raw.length);
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(encoded));
    }
}

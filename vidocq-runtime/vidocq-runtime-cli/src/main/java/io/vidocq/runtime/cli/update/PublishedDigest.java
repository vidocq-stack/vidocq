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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Checks a downloaded file against the checksum its repository publishes next to it, {@code <url>.sha256}, else
 * {@code <url>.sha1}: the files a Maven deployment uploads with each artifact, which Maven Central and the snapshot
 * repository serve (BUG-20261221-48). A file without a published checksum, or one that does not match it, is refused.
 */
final class PublishedDigest {

    /** A published checksum file, the algorithm it holds and the length of its hexadecimal form. */
    private record Kind(String extension, String algorithm, int length) {}

    /** In order of preference. */
    private static final List<Kind> KINDS = List.of(
            new Kind(".sha256", "SHA-256", 64),
            new Kind(".sha1", "SHA-1", 40));

    private static final Pattern HEX = Pattern.compile("[0-9a-f]+");

    private PublishedDigest() {}

    /**
     * Refuses {@code file}, downloaded from {@code url}, unless it matches the checksum published next to it.
     *
     * @param fetch reads a URL, empty when it does not answer 200
     * @throws IOException when no checksum is published, or the file does not match it
     */
    static void verify(Path file, String url, Function<String, Optional<String>> fetch) throws IOException {
        for (Kind kind : KINDS) {
            Optional<String> published = fetch.apply(url + kind.extension());
            if (published.isEmpty()) {
                continue;
            }
            String expected = firstToken(published.get());
            if (expected.length() != kind.length() || !HEX.matcher(expected).matches()) {
                throw new IOException("The checksum published at " + url + kind.extension() + " is not a "
                        + kind.algorithm() + " checksum: the download is refused.");
            }
            String actual = of(file, kind.algorithm());
            if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                    actual.getBytes(StandardCharsets.US_ASCII))) {
                throw new IOException("The download of " + url + " does not match its published "
                        + kind.algorithm() + " checksum: it is refused.");
            }
            return;
        }
        throw new IOException("There is no published checksum for " + url + " (.sha256 or .sha1): the download is"
                + " refused.");
    }

    /** The hexadecimal digest of {@code file} with {@code algorithm}, in lower case. */
    static String of(Path file, String algorithm) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(algorithm + " is not available in this JDK", e);
        }
        try (InputStream in = new DigestInputStream(Files.newInputStream(file), digest)) {
            in.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /** A checksum file holds the digest, optionally followed by white space and the name of the file. */
    private static String firstToken(String content) {
        String stripped = content.strip();
        int end = 0;
        while (end < stripped.length() && !Character.isWhitespace(stripped.charAt(end))) {
            end++;
        }
        return stripped.substring(0, end).toLowerCase(Locale.ROOT);
    }
}

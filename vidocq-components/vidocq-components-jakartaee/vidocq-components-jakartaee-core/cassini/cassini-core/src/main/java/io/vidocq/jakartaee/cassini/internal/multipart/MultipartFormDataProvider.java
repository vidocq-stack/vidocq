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
package io.vidocq.jakartaee.cassini.internal.multipart;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.EntityPart;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.MessageBodyWriter;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * §3.5.4: MBR/MBW for {@code List<EntityPart>} over {@code multipart/form-data}.
 *
 * <p>Minimal RFC 7578 parser: for each part, reads the {@code Content-Disposition}
 * and {@code Content-Type} headers, then the content up to the next boundary.</p>
 *
 * <p>The reader parses in time linear in the body, and refuses a boundary longer than
 * {@value #MAX_BOUNDARY_LENGTH} characters (400), a body with more than {@value #DEFAULT_MAX_PARTS}
 * parts, a part whose header section is longer than {@value #DEFAULT_MAX_PART_HEADER_SIZE} bytes
 * and a part of more than {@value #DEFAULT_MAX_PART_HEADERS} header lines (413); the system properties
 * {@value #MAX_PARTS}, {@value #MAX_PART_HEADER_SIZE} and {@value #MAX_PART_HEADERS} change the last three
 * (BUG-20261204-14, BUG-20261218-07).</p>
 */
@Consumes("multipart/form-data")
@Produces("multipart/form-data")
public final class MultipartFormDataProvider
        implements MessageBodyReader<List<EntityPart>>, MessageBodyWriter<List<EntityPart>> {

    private static final String CONTENT_TYPE = "Content-Type";
    private static final String CONTENT_DISPOSITION = "Content-Disposition";
    private static final byte[] CRLF = {'\r', '\n'};
    private static final int CONTENT_TOO_LARGE = 413;

    /** RFC 2046: a boundary has 1 to 70 characters; a longer one is a 400. */
    static final int MAX_BOUNDARY_LENGTH = 70;
    /** System property: the parts a request body may hold (BUG-20261204-14). */
    static final String MAX_PARTS = "io.vidocq.cassini.multipart.maxParts";
    /** Default of {@link #MAX_PARTS}. */
    static final int DEFAULT_MAX_PARTS = 1_000;
    /** System property: the bytes of the header section of one part of a request body (BUG-20261204-14). */
    static final String MAX_PART_HEADER_SIZE = "io.vidocq.cassini.multipart.maxPartHeaderSize";
    /** Default of {@link #MAX_PART_HEADER_SIZE}. */
    static final int DEFAULT_MAX_PART_HEADER_SIZE = 8_192;
    /** System property: the header lines of one part of a request body (vidocq-security-scans#98). */
    static final String MAX_PART_HEADERS = "io.vidocq.cassini.multipart.maxPartHeaders";
    /** Default of {@link #MAX_PART_HEADERS}. */
    static final int DEFAULT_MAX_PART_HEADERS = 16;

    @Override
    public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
        return List.class.isAssignableFrom(type)
                && (isListOfEntityPart(genericType) || isMultipart(mediaType));
    }

    @Override
    public boolean isWriteable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
        return List.class.isAssignableFrom(type)
                && (isListOfEntityPart(genericType) || isMultipart(mediaType));
    }

    private static boolean isMultipart(MediaType mt) {
        return mt != null && "multipart".equalsIgnoreCase(mt.getType())
                && "form-data".equalsIgnoreCase(mt.getSubtype());
    }

    private static boolean isListOfEntityPart(Type genericType) {
        if (!(genericType instanceof ParameterizedType pt)) return false;
        if (pt.getActualTypeArguments().length != 1) return false;
        Type a = pt.getActualTypeArguments()[0];
        return a == EntityPart.class
                || (a instanceof Class<?> c && EntityPart.class.isAssignableFrom(c));
    }

    @Override
    public List<EntityPart> readFrom(Class<List<EntityPart>> type, Type genericType,
                                     Annotation[] annotations, MediaType mediaType,
                                     MultivaluedMap<String, String> httpHeaders, InputStream entityStream)
            throws IOException, WebApplicationException {
        String boundary = mediaType.getParameters().get("boundary");
        if (boundary == null || boundary.isEmpty())
            throw new WebApplicationException("multipart/form-data missing boundary parameter", 400);
        if (boundary.length() > MAX_BOUNDARY_LENGTH)
            throw new WebApplicationException("multipart/form-data boundary longer than " + MAX_BOUNDARY_LENGTH
                    + " characters", 400);
        return parse(entityStream.readAllBytes(), boundary, limit(MAX_PARTS, DEFAULT_MAX_PARTS),
                limit(MAX_PART_HEADER_SIZE, DEFAULT_MAX_PART_HEADER_SIZE), limit(MAX_PART_HEADERS, DEFAULT_MAX_PART_HEADERS));
    }

    /** The positive integer of a system property, read when a body is read, or its default. */
    private static int limit(String property, int defaultValue) {
        Integer configured = Integer.getInteger(property);
        return configured == null || configured <= 0 ? defaultValue : configured;
    }

    @Override
    public void writeTo(List<EntityPart> parts, Class<?> type, Type genericType,
                        Annotation[] annotations, MediaType mediaType,
                        MultivaluedMap<String, Object> httpHeaders, OutputStream entityStream)
            throws IOException, WebApplicationException {
        String boundary = mediaType.getParameters().get("boundary");
        if (boundary == null || boundary.isEmpty()) {
            boundary = "Boundary_" + UUID.randomUUID().toString().replace("-", "");
        }
        // §3.5.4: force the wire Content-Type to include the boundary,
        // regardless of the initial mediaType value — without it, the
        // receiver cannot parse the body.
        httpHeaders.putSingle(CONTENT_TYPE, "multipart/form-data; boundary=" + boundary);
        write(parts, boundary, entityStream);
    }

    /**
     * RFC 7578: serializes parts as multipart/form-data. The boundary must be one the reader accepts (RFC 2046: 1 to 70
     * of its characters, not ending with a space); a name or a file name is a quoted-string, its {@code "} and
     * {@code \} escaped; a header line with a CR or a LF is refused: it would start a header or a part of its own
     * (vidocq-security-scans#99).
     *
     * @throws IllegalArgumentException for such a boundary or header
     */
    static void write(List<EntityPart> parts, String boundary, OutputStream out) throws IOException {
        checkBoundary(boundary);
        byte[] dashBoundary = ("--" + boundary).getBytes(StandardCharsets.UTF_8);
        for (EntityPart p : parts) {
            out.write(dashBoundary); out.write(CRLF);
            writePartHeaders(p, out);
            out.write(CRLF);
            // Content
            byte[] body = (p instanceof CassiniEntityPart cep)
                    ? cep.rawContent()
                    : p.getContent().readAllBytes();
            out.write(body);
            out.write(CRLF);
        }
        out.write(dashBoundary);
        out.write(new byte[]{'-', '-'});
        out.write(CRLF);
    }

    /** RFC 2046 §5.1.1: 1 to 70 {@code bchars}, the last not a space. */
    private static void checkBoundary(String boundary) {
        boolean valid = boundary != null && !boundary.isEmpty() && boundary.length() <= MAX_BOUNDARY_LENGTH
                && boundary.charAt(boundary.length() - 1) != ' ';
        for (int i = 0; valid && i < boundary.length(); i++) {
            char c = boundary.charAt(i);
            valid = c < 128 && (Character.isLetterOrDigit(c) || "'()+_,-./:=? ".indexOf(c) >= 0);
        }
        if (!valid) {
            throw new IllegalArgumentException("multipart/form-data boundary that RFC 2046 does not allow: 1 to "
                    + MAX_BOUNDARY_LENGTH + " letters, digits or '()+_,-./:=? characters, not ending with a space");
        }
    }

    /** Content-Disposition, Content-Type, then the other headers of a part, one per line. */
    private static void writePartHeaders(EntityPart p, OutputStream out) throws IOException {
        StringBuilder cd = new StringBuilder(CONTENT_DISPOSITION + ": form-data; name=")
                .append(quoted(p.getName()));
        p.getFileName().ifPresent(fn -> cd.append("; filename=").append(quoted(fn)));
        writeLine(cd.toString(), out);
        MediaType mt = p.getMediaType();
        if (mt != null) {
            writeLine(CONTENT_TYPE + ": " + mt, out);
        }
        for (var e : p.getHeaders().entrySet()) {
            if (CONTENT_DISPOSITION.equalsIgnoreCase(e.getKey()) || CONTENT_TYPE.equalsIgnoreCase(e.getKey())) continue;
            for (String v : e.getValue()) {
                writeLine(e.getKey() + ": " + v, out);
            }
        }
    }

    /** {@code value} as an RFC 2045 quoted-string, its {@code "} and {@code \} escaped. */
    private static String quoted(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') out.append('\\');
            out.append(c);
        }
        return out.append('"').toString();
    }

    /** Writes one header line and its CRLF; a CR or a LF in it is refused. */
    private static void writeLine(String line, OutputStream out) throws IOException {
        if (line.indexOf('\r') >= 0 || line.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("multipart/form-data header with a line break: "
                    + line.substring(0, line.indexOf(':') + 1));
        }
        out.write(line.getBytes(StandardCharsets.UTF_8));
        out.write(CRLF);
    }

    /** RFC 7578: parses a multipart/form-data body into parts, with the default limits. */
    static List<EntityPart> parse(byte[] body, String boundary) {
        return parse(body, boundary, DEFAULT_MAX_PARTS, DEFAULT_MAX_PART_HEADER_SIZE);
    }

    /**
     * RFC 7578: parses a multipart/form-data body into parts, in time linear in its length
     * (BUG-20261204-14). The delimiter search reads each byte once, and the header lines of a
     * part are looked for only before the delimiter that ends it.
     *
     * @param maxParts           the parts the body may hold, named or not; one more is a 413
     * @param maxPartHeaderSize  the bytes of the header section of a part, empty line included;
     *                           a part whose section does not end within them is a 413
     */
    static List<EntityPart> parse(byte[] body, String boundary, int maxParts, int maxPartHeaderSize) {
        return parse(body, boundary, maxParts, maxPartHeaderSize, DEFAULT_MAX_PART_HEADERS);
    }

    /**
     * As {@link #parse(byte[], String, int, int)}, with at most {@code maxPartHeaders} header lines in a part: within
     * the other bounds, many short lines kept many times the body on the heap, a string, a list and a map entry each
     * (vidocq-security-scans#98).
     */
    static List<EntityPart> parse(byte[] body, String boundary, int maxParts, int maxPartHeaderSize,
                                  int maxPartHeaders) {
        List<EntityPart> out = new ArrayList<>();
        byte[] dashBoundary = ("--" + boundary).getBytes(StandardCharsets.UTF_8);
        // RFC 2046 §5.1.1: a delimiter is CRLF, then "--" and the boundary; only the first may open the body
        byte[] crlfDash = new byte[dashBoundary.length + 2];
        crlfDash[0] = '\r';
        crlfDash[1] = '\n';
        System.arraycopy(dashBoundary, 0, crlfDash, 2, dashBoundary.length);
        Delimiter delimiter = new Delimiter(crlfDash);
        int afterDash = opening(body, dashBoundary, delimiter);
        int parts = 0;
        while (afterDash >= 0 && !closes(body, afterDash)) {
            int start = lineEnd(body, afterDash);
            int next = next(body, start, delimiter);
            if (next < 0) break; // the body ends before the delimiter that would end this part
            if (++parts > maxParts) {
                throw new WebApplicationException("multipart/form-data body with more than " + maxParts
                        + " parts (system property " + MAX_PARTS + ")", CONTENT_TOO_LARGE);
            }
            readPart(body, start, next, maxPartHeaderSize, maxPartHeaders, out);
            afterDash = next + delimiter.length();
        }
        return out;
    }

    /** The index after the {@code --boundary} of the first delimiter, at the start of the body or after a preamble; -1. */
    private static int opening(byte[] body, byte[] dashBoundary, Delimiter delimiter) {
        if (body.length >= dashBoundary.length
                && Arrays.equals(body, 0, dashBoundary.length, dashBoundary, 0, dashBoundary.length)
                && (closes(body, dashBoundary.length) || lineEnd(body, dashBoundary.length) >= 0)) {
            return dashBoundary.length;
        }
        int first = next(body, 0, delimiter);
        return first < 0 ? -1 : first + delimiter.length();
    }

    /**
     * The index of the next delimiter at or after {@code from}: CRLF and {@code --boundary}, then padding and a line
     * end, or {@code --}. An occurrence followed by anything else is content, as one in the middle of a line, so that
     * a field cannot open a part a conforming parser does not see (vidocq-security-scans#99).
     */
    private static int next(byte[] body, int from, Delimiter delimiter) {
        for (int at = delimiter.find(body, from); at >= 0; at = delimiter.find(body, at + 1)) {
            int after = at + delimiter.length();
            if (closes(body, after) || lineEnd(body, after) >= 0) return at;
        }
        return -1;
    }

    /** Whether {@code --} follows a delimiter at {@code idx}: the close delimiter. */
    private static boolean closes(byte[] body, int idx) {
        return idx + 1 < body.length && body[idx] == '-' && body[idx + 1] == '-';
    }

    /** RFC 2046: the index after the transport padding (spaces, tabs) and the CRLF at {@code idx}; -1 without them. */
    private static int lineEnd(byte[] body, int idx) {
        int i = idx;
        while (i < body.length && (body[i] == ' ' || body[i] == '\t')) i++;
        return i + 1 < body.length && body[i] == '\r' && body[i + 1] == '\n' ? i + 2 : -1;
    }

    /** Reads the part between {@code start} and its closing delimiter at {@code end} into {@code out};
     *  a part without a name, or whose headers do not end before {@code end}, is dropped. */
    private static void readPart(byte[] body, int start, int end, int maxHeaderSize, int maxHeaders,
                                 List<EntityPart> out) {
        PartHeaders head = new PartHeaders();
        int contentStart = head.read(body, start, end, maxHeaderSize, maxHeaders);
        if (contentStart < 0 || head.name == null) return;
        // the CRLF before the delimiter belongs to it: the content ends where the delimiter starts
        out.add(new CassiniEntityPart(head.name, head.fileName, head.contentType, head.headers,
                Arrays.copyOfRange(body, contentStart, end)));
    }

    /** The headers of one part, with its name, file name and media type. */
    private static final class PartHeaders {
        private final MultivaluedMap<String, String> headers = new MultivaluedHashMap<>();
        private String name;
        private String fileName;
        private MediaType contentType;

        /**
         * Reads the header lines from {@code start} up to the empty line, which must end before
         * {@code end}; returns the index of the content, or -1 when no empty line comes before
         * {@code end}. A section longer than {@code maxSize} bytes, or of more than {@code maxLines} lines, is a 413.
         */
        int read(byte[] body, int start, int end, int maxSize, int maxLines) {
            int limit = (int) Math.min(end, (long) start + maxSize);
            int idx = start;
            int lines = 0;
            for (int eol = crlf(body, idx, limit); eol >= 0; eol = crlf(body, idx, limit)) {
                int lineStart = idx;
                idx = eol + 2;
                if (eol == lineStart) return idx;
                if (++lines > maxLines) {
                    throw new WebApplicationException("multipart/form-data part with more than " + maxLines
                            + " header lines (system property " + MAX_PART_HEADERS + ")", CONTENT_TOO_LARGE);
                }
                add(new String(body, lineStart, eol - lineStart, StandardCharsets.UTF_8));
            }
            if (limit < end) {
                throw new WebApplicationException("multipart/form-data part with a header section longer than "
                        + maxSize + " bytes (system property " + MAX_PART_HEADER_SIZE + ")", CONTENT_TOO_LARGE);
            }
            return -1;
        }

        /** Index of the first CRLF that ends before {@code to}, from {@code from}, or -1. */
        private static int crlf(byte[] body, int from, int to) {
            for (int i = from; i + 1 < to; i++) {
                if (body[i] == '\r' && body[i + 1] == '\n') return i;
            }
            return -1;
        }

        private void add(String line) {
            int colon = line.indexOf(':');
            if (colon < 0) return;
            String hname = line.substring(0, colon).trim();
            String hvalue = line.substring(colon + 1).trim();
            headers.add(hname, hvalue);
            if (CONTENT_DISPOSITION.equalsIgnoreCase(hname)) {
                Map<String, String> parameters = parameters(hvalue);
                name = parameters.get("name");
                fileName = parameters.get("filename");
            } else if (CONTENT_TYPE.equalsIgnoreCase(hname)) {
                try {
                    contentType = MediaType.valueOf(hvalue);
                } catch (RuntimeException _) {
                    // malformed: the part keeps the media type it had, if any
                }
            }
        }

        /**
         * RFC 7578 §4.2, RFC 2045 §5.1: the parameters of a {@code Content-Disposition} value, separated by {@code ;}
         * after its type, each a token or a quoted-string whose quoted pairs are unescaped. Names are in lower case,
         * the first of a name wins, and a quoted-string that does not end leaves its parameter out. A {@code name=}
         * inside a quoted file name is no parameter: it named the part (CASSINI-026, vidocq-security-scans#99).
         */
        static Map<String, String> parameters(String value) {
            Map<String, String> out = new HashMap<>();
            int n = value.length();
            int i = value.indexOf(';');
            while (i >= 0 && i < n) {
                int equals = i + 1;
                while (equals < n && value.charAt(equals) != '=' && value.charAt(equals) != ';') equals++;
                if (equals >= n || value.charAt(equals) == ';') {
                    i = equals;
                    continue;
                }
                String parameter = value.substring(i + 1, equals).trim().toLowerCase(Locale.ROOT);
                int v = equals + 1;
                while (v < n && (value.charAt(v) == ' ' || value.charAt(v) == '\t')) v++;
                i = v < n && value.charAt(v) == '"' ? quotedValue(value, v, parameter, out)
                        : tokenValue(value, v, parameter, out);
            }
            return out;
        }

        /** Adds the quoted-string at {@code open} unless it does not end; returns the next {@code ;}, or -1. */
        private static int quotedValue(String value, int open, String parameter, Map<String, String> out) {
            StringBuilder text = new StringBuilder();
            int c = open + 1;
            while (c < value.length() && value.charAt(c) != '"') {
                if (value.charAt(c) == '\\' && c + 1 < value.length()) c++;
                text.append(value.charAt(c++));
            }
            if (c >= value.length()) return -1;
            out.putIfAbsent(parameter, text.toString());
            return value.indexOf(';', c);
        }

        /** Adds the token from {@code start} to the next {@code ;}; returns that {@code ;}, or -1. */
        private static int tokenValue(String value, int start, String parameter, Map<String, String> out) {
            int end = value.indexOf(';', start);
            out.putIfAbsent(parameter, value.substring(start, end < 0 ? value.length() : end).trim());
            return end;
        }
    }

    /**
     * A delimiter with its Knuth-Morris-Pratt table: a search reads each byte of the body once,
     * whatever the partial matches it holds (BUG-20261204-14).
     */
    static final class Delimiter {
        private final byte[] bytes;
        /** {@code fallback[i]}: the length of the longest proper prefix of {@code bytes[0..i]} that is also its suffix. */
        private final int[] fallback;

        Delimiter(byte[] bytes) {
            this.bytes = bytes;
            this.fallback = new int[bytes.length];
            int k = 0;
            for (int i = 1; i < bytes.length; i++) {
                while (k > 0 && bytes[i] != bytes[k]) k = fallback[k - 1];
                if (bytes[i] == bytes[k]) k++;
                fallback[i] = k;
            }
        }

        int length() {
            return bytes.length;
        }

        /** Index of the first occurrence in {@code haystack} at or after {@code from}, or -1. */
        int find(byte[] haystack, int from) {
            return find(haystack, from, haystack.length);
        }

        /** Index of the first occurrence in {@code haystack[from, to)}, or -1. */
        int find(byte[] haystack, int from, int to) {
            int k = 0;
            for (int i = from; i < to; i++) {
                while (k > 0 && haystack[i] != bytes[k]) k = fallback[k - 1];
                if (haystack[i] == bytes[k]) k++;
                if (k == bytes.length) return i - k + 1;
            }
            return -1;
        }
    }
}

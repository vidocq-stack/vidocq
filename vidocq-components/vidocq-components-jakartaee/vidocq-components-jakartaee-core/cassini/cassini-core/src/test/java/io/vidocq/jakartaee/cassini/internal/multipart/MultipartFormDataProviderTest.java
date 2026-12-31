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

import io.vidocq.jakartaee.cassini.internal.runtime.CassiniRuntimeDelegate;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.EntityPart;
import jakarta.ws.rs.core.GenericType;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §3.5.4: the {@code multipart/form-data} reader and writer of {@code List<EntityPart>} (RFC 7578).
 */
class MultipartFormDataProviderTest {

    private static final String BOUNDARY_PARAM = "boundary";
    private static final String DELIMITER = "--XyZ";
    private static final String HELLO = "Hello";
    private static final String CLOSE_DELIMITER = "--XyZ--";
    private static final String A_JSON = "a.json";
    private static final String X_EXTRA = "X-Extra";
    private static final String CONTENT_TYPE = "Content-Type";

    private static final String BOUNDARY = "XyZ";
    private static final Annotation[] NONE = new Annotation[0];
    private static final Type LIST_OF_PARTS = new GenericType<List<EntityPart>>() { }.getType();
    private static final MediaType FORM_DATA = MediaType.MULTIPART_FORM_DATA_TYPE;
    private static final MediaType FORM_DATA_WITH_BOUNDARY =
            new MediaType("multipart", "form-data", Map.of(BOUNDARY_PARAM, BOUNDARY));
    private static final String CRLF = "\r\n";

    private final MultipartFormDataProvider provider = new MultipartFormDataProvider();

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    // ---- isReadable / isWriteable ----

    @Test
    void aListOfEntityPartsIsHandledWhateverTheMediaType() {
        assertTrue(provider.isReadable(List.class, LIST_OF_PARTS, NONE, MediaType.TEXT_PLAIN_TYPE));
        assertTrue(provider.isWriteable(List.class, LIST_OF_PARTS, NONE, null));
        Type listOfImpl = new GenericType<List<CassiniEntityPart>>() { }.getType();
        assertTrue(provider.isReadable(List.class, listOfImpl, NONE, null), "a list of an EntityPart subtype");
    }

    @Test
    void aRawListIsHandledOnlyAsMultipartFormData() {
        assertTrue(provider.isReadable(List.class, List.class, NONE, FORM_DATA));
        assertTrue(provider.isWriteable(List.class, List.class, NONE, FORM_DATA));
        assertFalse(provider.isReadable(List.class, List.class, NONE, null));
        assertFalse(provider.isReadable(List.class, List.class, NONE, MediaType.valueOf("multipart/mixed")));
        assertFalse(provider.isWriteable(List.class, new GenericType<List<String>>() { }.getType(), NONE,
                MediaType.APPLICATION_JSON_TYPE));
        assertFalse(provider.isWriteable(List.class, new GenericType<Map<String, EntityPart>>() { }.getType(), NONE,
                MediaType.APPLICATION_JSON_TYPE), "two type arguments");
    }

    @Test
    void aTypeThatIsNotAListIsNeverHandled() {
        assertFalse(provider.isReadable(String.class, String.class, NONE, FORM_DATA));
        assertFalse(provider.isWriteable(String.class, String.class, NONE, FORM_DATA));
    }

    // ---- reading ----

    @Test
    void readsEveryNamedPartWithItsHeadersFileNameAndMediaType() throws IOException {
        String body = "preamble to ignore" + CRLF
                + DELIMITER + CRLF
                + "Content-Disposition: form-data; name=\"title\"" + CRLF
                + CRLF
                + HELLO + CRLF
                + DELIMITER + CRLF
                + "Content-Disposition: form-data; name=\"doc\"; filename=\"a.json\"" + CRLF
                + "Content-Type: application/json" + CRLF
                + "X-Extra: 1" + CRLF
                + "a header line without colon" + CRLF
                + CRLF
                + "{\"a\":1}" + CRLF
                + DELIMITER + CRLF
                + "Content-Disposition: form-data; name=bare; other=x" + CRLF
                + "Content-Type: not a media type" + CRLF
                + CRLF
                + "unquoted" + CRLF
                + DELIMITER + CRLF
                + "Content-Disposition: form-data" + CRLF
                + CRLF
                + "anonymous parts are dropped" + CRLF
                + CLOSE_DELIMITER + CRLF;

        List<EntityPart> parts = read(body);

        assertEquals(3, parts.size());
        EntityPart title = parts.get(0);
        assertEquals("title", title.getName());
        assertEquals(Optional.empty(), title.getFileName());
        assertEquals(MediaType.TEXT_PLAIN_TYPE, title.getMediaType());
        assertEquals(HELLO, title.getContent(String.class));

        EntityPart doc = parts.get(1);
        assertEquals("doc", doc.getName());
        assertEquals(Optional.of(A_JSON), doc.getFileName());
        assertEquals(MediaType.APPLICATION_JSON_TYPE, doc.getMediaType());
        assertEquals("1", doc.getHeaders().getFirst(X_EXTRA));
        assertEquals("{\"a\":1}", new String(doc.getContent().readAllBytes(), StandardCharsets.UTF_8));

        EntityPart bare = parts.get(2);
        assertEquals("bare", bare.getName());
        assertEquals(MediaType.TEXT_PLAIN_TYPE, bare.getMediaType(), "an unparseable Content-Type is ignored");
        assertEquals("unquoted", bare.getContent(String.class));
    }

    /** CASSINI-026: RFC 7578 does not order the parameters; "name=" must not match inside "filename=". */
    @Test
    void theNameIsFoundWhenTheFileNameComesFirst() throws IOException {
        String body = DELIMITER + CRLF
                + "Content-Disposition: form-data; filename=\"photo.png\"; name=\"upload\"" + CRLF
                + CRLF
                + "bytes" + CRLF
                + CLOSE_DELIMITER + CRLF;

        EntityPart part = read(body).get(0);

        assertEquals("upload", part.getName());
        assertEquals(Optional.of("photo.png"), part.getFileName());
    }

    @Test
    void aBodyWithoutTheBoundaryOrWithATruncatedPartHasNoPart() throws IOException {
        assertTrue(read("no boundary here").isEmpty());
        assertTrue(read(DELIMITER + CRLF + "Content-Disposition: form-data; name=\"a\"" + CRLF + CRLF + "never closed")
                .isEmpty());
        assertTrue(read(DELIMITER + CRLF + "Content-Disposition: form-data; name=\"a\"").isEmpty(),
                "headers never ended");
    }

    @Test
    void aMissingBoundaryParameterIsABadRequest() {
        var in = new ByteArrayInputStream(new byte[0]);
        var noBoundary = assertThrows(WebApplicationException.class, () -> readFrom(FORM_DATA, in));
        assertEquals(400, noBoundary.getResponse().getStatus());
        var empty = new MediaType("multipart", "form-data", Map.of(BOUNDARY_PARAM, ""));
        var emptyBoundary = assertThrows(WebApplicationException.class, () -> readFrom(empty, in));
        assertEquals(400, emptyBoundary.getResponse().getStatus());
    }

    /** RFC 2046: transport padding after a delimiter, a preamble, an epilogue and a quoted boundary. */
    @Test
    void transportPaddingPreambleEpilogueAndQuotedBoundaryAreAccepted() throws IOException {
        String delimiter = "--a b'c";
        String body = "preamble" + CRLF
                + delimiter + " \t" + CRLF
                + "Content-Disposition: form-data; name=\"first\"" + CRLF
                + CRLF
                + "one" + CRLF
                + delimiter + CRLF
                + "Content-Disposition: form-data; name=\"second\"" + CRLF
                + CRLF
                + "two" + CRLF
                + delimiter + "--" + CRLF
                + "epilogue " + delimiter + CRLF;
        MediaType quoted = MediaType.valueOf("multipart/form-data; boundary=\"a b'c\"");

        List<EntityPart> parts = readFrom(quoted, new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));

        assertEquals(2, parts.size());
        assertEquals("one", parts.get(0).getContent(String.class));
        assertEquals("two", parts.get(1).getContent(String.class));
    }

    @Test
    void aBinaryPartKeepsItsLineBreaksAndDashes() throws IOException {
        byte[] content = {0, '\r', '\n', '-', '-', 'X', 'y', '\r', '\n', '\r', '\n', (byte) 0xFF, '\r'};
        var out = new ByteArrayOutputStream();
        out.writeBytes((DELIMITER + CRLF + "Content-Disposition: form-data; name=\"bin\"; filename=\"b\"" + CRLF
                + "Content-Type: application/octet-stream" + CRLF + CRLF).getBytes(StandardCharsets.UTF_8));
        out.writeBytes(content);
        out.writeBytes((CRLF + CLOSE_DELIMITER + CRLF).getBytes(StandardCharsets.UTF_8));

        List<EntityPart> parts = MultipartFormDataProvider.parse(out.toByteArray(), BOUNDARY);

        assertEquals(1, parts.size());
        assertArrayEquals(content, parts.get(0).getContent().readAllBytes());
    }

    /** BUG-20261204-14: the headers of a part end before the next delimiter, never after it. */
    @Test
    void aPartWhoseHeadersDoNotEndBeforeTheNextDelimiterIsDropped() throws IOException {
        String body = DELIMITER + CRLF
                + "Content-Disposition: form-data; name=\"broken\"" + CRLF
                + DELIMITER + CRLF
                + "Content-Disposition: form-data; name=\"ok\"" + CRLF
                + CRLF
                + "kept" + CRLF
                + CLOSE_DELIMITER + CRLF;

        List<EntityPart> parts = read(body);

        assertEquals(1, parts.size());
        assertEquals("ok", parts.get(0).getName());
        assertEquals("kept", parts.get(0).getContent(String.class));
    }

    @Test
    void aPartWithNothingBetweenTwoDelimitersIsDropped() throws IOException {
        assertTrue(read(DELIMITER + CRLF + CRLF + CLOSE_DELIMITER).isEmpty());
        assertTrue(read(DELIMITER + CRLF + DELIMITER + CRLF + CRLF + CLOSE_DELIMITER).isEmpty());
    }

    /** BUG-20261204-14: a body without CRLF made every part search the rest of the body. */
    @Test
    void aBodyWithoutLineBreaksIsParsedInLinearTime() {
        byte[] body = ("--B" + "x--B".repeat(256 * 1024) + "--").getBytes(StandardCharsets.US_ASCII);

        List<EntityPart> parts = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> MultipartFormDataProvider.parse(body, "B", Integer.MAX_VALUE,
                        MultipartFormDataProvider.DEFAULT_MAX_PART_HEADER_SIZE));

        assertTrue(parts.isEmpty());
    }

    @Test
    void tooManyPartsIsContentTooLarge() {
        byte[] body = ("--B" + "\r\nx\r\n--B".repeat(MultipartFormDataProvider.DEFAULT_MAX_PARTS + 1) + "--")
                .getBytes(StandardCharsets.US_ASCII);
        var in = new ByteArrayInputStream(body);
        var b = new MediaType("multipart", "form-data", Map.of(BOUNDARY_PARAM, "B"));

        var tooMany = assertThrows(WebApplicationException.class, () -> readFrom(b, in));

        assertEquals(413, tooMany.getResponse().getStatus());
    }

    @Test
    void asManyPartsAsTheLimitAreRead() {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 3; i++) {
            body.append(DELIMITER).append(CRLF).append("Content-Disposition: form-data; name=\"p").append(i)
                    .append('"').append(CRLF).append(CRLF).append(i).append(CRLF);
        }
        byte[] bytes = body.append(CLOSE_DELIMITER).toString().getBytes(StandardCharsets.UTF_8);

        assertEquals(3, MultipartFormDataProvider.parse(bytes, BOUNDARY, 3, 100).size());
        var tooMany = assertThrows(WebApplicationException.class,
                () -> MultipartFormDataProvider.parse(bytes, BOUNDARY, 2, 100));
        assertEquals(413, tooMany.getResponse().getStatus());
    }

    @Test
    void aHeaderSectionLongerThanTheLimitIsContentTooLarge() {
        String head = "Content-Disposition: form-data; name=\"a\"" + CRLF + CRLF;
        byte[] body = (DELIMITER + CRLF + head + "v" + CRLF + CLOSE_DELIMITER).getBytes(StandardCharsets.UTF_8);
        int size = head.length();

        assertEquals(1, MultipartFormDataProvider.parse(body, BOUNDARY, 10, size).size());
        var tooLong = assertThrows(WebApplicationException.class,
                () -> MultipartFormDataProvider.parse(body, BOUNDARY, 10, size - 1));
        assertEquals(413, tooLong.getResponse().getStatus());
    }

    /** {@code lines} header lines for one part: its {@code Content-Disposition}, then short ones, {@code noColon} of them without a colon. */
    private static String partWithHeaderLines(int lines, int noColon) {
        StringBuilder part = new StringBuilder(DELIMITER).append(CRLF)
                .append("Content-Disposition: form-data; name=\"a\"").append(CRLF);
        for (int i = 1; i < lines; i++) {
            part.append(i <= noColon ? "n" + i : "h" + i + ":").append(CRLF);
        }
        return part.append(CRLF).append("v").append(CRLF).toString();
    }

    private static InputStream body(String... parts) {
        return new ByteArrayInputStream((String.join("", parts) + CLOSE_DELIMITER).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * vidocq-security-scans#98: 1000 parts of 8 KiB of distinct short header lines (8.2 MB) kept 216 MiB on the
     * heap, within the bounds on the parts and on the bytes of a header section. A part holds at most
     * {@value MultipartFormDataProvider#DEFAULT_MAX_PART_HEADERS} header lines; one more is a 413.
     */
    @Test
    void manyShortHeaderLinesAreContentTooLarge() {
        int lines = MultipartFormDataProvider.DEFAULT_MAX_PART_HEADERS + 1;
        var in = body(partWithHeaderLines(lines, 0));
        var tooMany = assertThrows(WebApplicationException.class, () -> readFrom(FORM_DATA_WITH_BOUNDARY, in));
        assertEquals(413, tooMany.getResponse().getStatus());
        var withoutColon = body(partWithHeaderLines(lines, lines - 1));
        var counted = assertThrows(WebApplicationException.class,
                () -> readFrom(FORM_DATA_WITH_BOUNDARY, withoutColon));
        assertEquals(413, counted.getResponse().getStatus(), "a line without a colon counts too");
    }

    @Test
    void asManyHeaderLinesAsTheLimitAreRead() throws IOException {
        int lines = MultipartFormDataProvider.DEFAULT_MAX_PART_HEADERS;
        List<EntityPart> parts = readFrom(FORM_DATA_WITH_BOUNDARY, body(partWithHeaderLines(lines, 0)));
        assertEquals(1, parts.size());
        assertEquals(lines, parts.get(0).getHeaders().size());
    }

    @Test
    void theSystemPropertyRaisesTheHeaderLines() throws IOException {
        System.setProperty(MultipartFormDataProvider.MAX_PART_HEADERS, "32");
        try {
            assertEquals(1, readFrom(FORM_DATA_WITH_BOUNDARY, body(partWithHeaderLines(20, 0))).size());
        } finally {
            System.clearProperty(MultipartFormDataProvider.MAX_PART_HEADERS);
        }
    }

    // ---- RFC 2046 delimiters and RFC 7578 parameters (vidocq-security-scans#99) ----

    private static final String FIELD_A = "Content-Disposition: form-data; name=\"a\"";

    /** A delimiter in the middle of a line is content: a field cannot make a second one a conforming proxy does not see. */
    @Test
    void aDelimiterInTheMiddleOfALineIsContent() throws IOException {
        String smuggled = "value" + DELIMITER + CRLF + "Content-Disposition: form-data; name=\"b\"" + CRLF + CRLF
                + "smuggled";
        List<EntityPart> parts = read(DELIMITER + CRLF + FIELD_A + CRLF + CRLF + smuggled + CRLF + CLOSE_DELIMITER);
        assertEquals(1, parts.size());
        assertEquals("a", parts.get(0).getName());
        assertEquals(smuggled, parts.get(0).getContent(String.class));
    }

    /** A delimiter is followed by padding and a line end, or by {@code --}: anything else is content. */
    @Test
    void aDelimiterFollowedByOtherCharactersIsContent() throws IOException {
        String content = "x" + CRLF + DELIMITER + "z";
        List<EntityPart> parts = read(DELIMITER + CRLF + FIELD_A + CRLF + CRLF + content + CRLF + DELIMITER + " \t"
                + CRLF + "Content-Disposition: form-data; name=\"b\"" + CRLF + CRLF + "y" + CRLF + CLOSE_DELIMITER);
        assertEquals(2, parts.size());
        assertEquals(content, parts.get(0).getContent(String.class));
        assertEquals("b", parts.get(1).getName());
    }

    /** A {@code name=} inside a quoted file name is no parameter of its own. */
    @Test
    void aQuotedFileNameHidesNoName() throws IOException {
        List<EntityPart> parts = read(DELIMITER + CRLF
                + "Content-Disposition: form-data; filename=\"x; name=evil\"; name=\"real\"" + CRLF + CRLF + "v" + CRLF
                + CLOSE_DELIMITER);
        assertEquals(1, parts.size());
        assertEquals("real", parts.get(0).getName());
        assertEquals("x; name=evil", parts.get(0).getFileName().orElseThrow());
    }

    @Test
    void aQuotedPairIsUnescaped() throws IOException {
        List<EntityPart> parts = read(DELIMITER + CRLF
                + "Content-Disposition: form-data; name=\"a\\\"b\"; filename=\"c\\\\d\"" + CRLF + CRLF + "v" + CRLF
                + CLOSE_DELIMITER);
        assertEquals("a\"b", parts.get(0).getName());
        assertEquals("c\\d", parts.get(0).getFileName().orElseThrow());
    }

    @Test
    void aNameAndAFileNameWithQuotesAndBackslashesReadBackIdentically() throws IOException {
        List<EntityPart> parts = List.of(new CassiniEntityPartBuilder("a\"b\\c").fileName("f\"; name=x.txt")
                .content(HELLO).build());
        var out = new ByteArrayOutputStream();
        MultipartFormDataProvider.write(parts, BOUNDARY, out);
        List<EntityPart> back = MultipartFormDataProvider.parse(out.toByteArray(), BOUNDARY);
        assertEquals(1, back.size());
        assertEquals("a\"b\\c", back.get(0).getName());
        assertEquals("f\"; name=x.txt", back.get(0).getFileName().orElseThrow());
    }

    @Test
    void theWriterRefusesALineBreakInANameAFileNameOrAHeader() throws IOException {
        var out = new ByteArrayOutputStream();
        for (EntityPart part : List.of(new CassiniEntityPartBuilder("a\r\nX-Injected: 1").content(HELLO).build(),
                new CassiniEntityPartBuilder("a").fileName("f\nx").content(HELLO).build(),
                new CassiniEntityPartBuilder("a").header(X_EXTRA, "1\r\nX-Injected: 1").content(HELLO).build())) {
            List<EntityPart> one = List.of(part);
            assertThrows(IllegalArgumentException.class, () -> MultipartFormDataProvider.write(one, BOUNDARY, out));
        }
    }

    @Test
    void theWriterRefusesABoundaryTheReaderRefuses() throws IOException {
        List<EntityPart> parts = List.of(new CassiniEntityPartBuilder("a").content(HELLO).build());
        var out = new ByteArrayOutputStream();
        String tooLong = "b".repeat(71);
        assertThrows(IllegalArgumentException.class, () -> MultipartFormDataProvider.write(parts, tooLong, out));
        assertThrows(IllegalArgumentException.class, () -> MultipartFormDataProvider.write(parts, "a\r\nb", out));
        assertThrows(IllegalArgumentException.class, () -> MultipartFormDataProvider.write(parts, "ends with space ", out));
        MultipartFormDataProvider.write(parts, "b".repeat(70), out);
    }

    /** RFC 2046 limits a boundary to 70 characters; a longer one made the delimiter search slower. */
    @Test
    void aBoundaryLongerThanSeventyCharactersIsABadRequest() throws IOException {
        String longest = "b".repeat(70);
        String body = "--" + longest + CRLF + "Content-Disposition: form-data; name=\"a\"" + CRLF + CRLF + "v" + CRLF
                + "--" + longest + "--";
        var ok = new MediaType("multipart", "form-data", Map.of(BOUNDARY_PARAM, longest));
        assertEquals(1, readFrom(ok, new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))).size());

        var tooLong = new MediaType("multipart", "form-data", Map.of(BOUNDARY_PARAM, longest + "b"));
        var in = new ByteArrayInputStream(new byte[0]);
        var refused = assertThrows(WebApplicationException.class, () -> readFrom(tooLong, in));
        assertEquals(400, refused.getResponse().getStatus());
    }

    /** BUG-20261204-14: the delimiter search is linear, whatever partial matches the body holds. */
    @Test
    void theDelimiterIsFoundAfterPartialMatches() {
        assertEquals(3, find("aaaab", 0, "ab"));
        assertEquals(9, find("ababcabababd", 0, "abd"));
        assertEquals(-1, find("------", 0, "-------"));
        assertEquals(4, find("-----x--x", 1, "-x"));
        assertEquals(5, find("ababaab", 3, "ab"));
        assertEquals(-1, find("ab", 1, "ab"));
        String dashes = "-".repeat(72);
        assertEquals(1_000_000, find("-".repeat(1_000_071) + "x", 0, dashes.substring(1) + "x"));
    }

    // ---- writing ----

    @Test
    void writesPartsThatReadBackIdentically() throws IOException {
        List<EntityPart> parts = List.of(
                new CassiniEntityPartBuilder("title").content(HELLO).build(),
                new CassiniEntityPartBuilder("doc").fileName(A_JSON).mediaType(MediaType.APPLICATION_JSON_TYPE)
                        .header(X_EXTRA, "1", "2").header(CONTENT_TYPE, "ignored/duplicate")
                        .content("{}").build(),
                new ForeignPart("foreign", "from another implementation"));
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        var out = new ByteArrayOutputStream();

        provider.writeTo(parts, List.class, LIST_OF_PARTS, NONE, FORM_DATA_WITH_BOUNDARY, headers, out);

        assertEquals("multipart/form-data; boundary=" + BOUNDARY, headers.getFirst(CONTENT_TYPE));
        String wire = out.toString(StandardCharsets.UTF_8);
        assertTrue(wire.endsWith(CLOSE_DELIMITER + CRLF), wire);
        assertFalse(wire.contains("ignored/duplicate"), "Content-Type is written once, from the media type");
        List<EntityPart> back = MultipartFormDataProvider.parse(out.toByteArray(), BOUNDARY);
        assertEquals(3, back.size());
        assertEquals(HELLO, back.get(0).getContent(String.class));
        assertEquals(Optional.of(A_JSON), back.get(1).getFileName());
        assertEquals(MediaType.APPLICATION_JSON_TYPE, back.get(1).getMediaType());
        assertEquals(List.of("1", "2"), back.get(1).getHeaders().get(X_EXTRA));
        assertEquals("from another implementation", back.get(2).getContent(String.class));
    }

    @Test
    void aWriterWithoutBoundaryInventsOneAndAnnouncesIt() throws IOException {
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        var out = new ByteArrayOutputStream();

        provider.writeTo(List.of(new CassiniEntityPartBuilder("a").content("x").build()), List.class,
                LIST_OF_PARTS, NONE, FORM_DATA, headers, out);

        String contentType = (String) headers.getFirst(CONTENT_TYPE);
        String boundary = MediaType.valueOf(contentType).getParameters().get(BOUNDARY_PARAM);
        assertTrue(boundary.startsWith("Boundary_"), contentType);
        assertEquals("x", MultipartFormDataProvider.parse(out.toByteArray(), boundary).get(0).getContent(String.class));
    }

    private static int find(String body, int from, String delimiter) {
        byte[] haystack = body.getBytes(StandardCharsets.US_ASCII);
        return new MultipartFormDataProvider.Delimiter(delimiter.getBytes(StandardCharsets.US_ASCII))
                .find(haystack, from, haystack.length);
    }

    private List<EntityPart> read(String body) throws IOException {
        return readFrom(FORM_DATA_WITH_BOUNDARY, new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private List<EntityPart> readFrom(MediaType mediaType, InputStream in) throws IOException {
        return provider.readFrom((Class) List.class, LIST_OF_PARTS, NONE, mediaType, new MultivaluedHashMap<>(), in);
    }

    /** An {@link EntityPart} that is not Cassini's: its content is read through {@link #getContent()}. */
    private record ForeignPart(String name, String text) implements EntityPart {
        @Override public String getName() { return name; }
        @Override public Optional<String> getFileName() { return Optional.empty(); }
        @Override public InputStream getContent() {
            return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
        }
        @Override public <T> T getContent(Class<T> type) { throw new UnsupportedOperationException(); }
        @Override public <T> T getContent(GenericType<T> type) { throw new UnsupportedOperationException(); }
        @Override public MultivaluedMap<String, String> getHeaders() { return new MultivaluedHashMap<>(); }
        @Override public MediaType getMediaType() { return null; }
    }
}

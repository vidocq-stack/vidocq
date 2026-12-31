package io.vidocq.transport.chappe.conformance;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.StatusCode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Anti request-smuggling conformance tests — RFC 9112 §6.3 and §11.2.
 *
 * <p>A request whose framing is ambiguous (a {@code Transfer-Encoding} whose final coding is not
 * {@code chunked}, both {@code Transfer-Encoding} and {@code Content-Length}, duplicate or
 * non-canonical {@code Content-Length} values) must be rejected with 400 and the connection
 * closed: the server never guesses between the two framings, so a front proxy and chappe cannot
 * disagree on where the body ends (CL.TE / TE.CL / CL.CL smuggling).</p>
 */
class Http11SmugglingTest {

    private Server server;
    private int port;

    @BeforeEach
    void setUp() {
        var router = Router.builder()
                .post("/echo", req -> {
                    byte[] body = req.body().asInputStream().readAllBytes();
                    return Response.ok(new String(body, StandardCharsets.UTF_8));
                })
                .post("/caught", req -> {
                    try {
                        req.body().asInputStream().readAllBytes();
                        return Response.ok("read");
                    } catch (IOException e) {
                        return Response.builder()
                                .status(StatusCode.CONFLICT)
                                .body(e.getMessage())
                                .build();
                    }
                })
                .post("/wrapped", req -> {
                    try {
                        req.body().asInputStream().readAllBytes();
                        return Response.ok("read");
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                })
                .post("/caught-then-failed", req -> {
                    try {
                        req.body().asInputStream().readAllBytes();
                    } catch (IOException _) {
                        // the application handles the broken body, then fails on its own
                    }
                    throw new IllegalStateException("a bug of the application");
                })
                .get("/nobody", _ -> Response.ok("no-body-expected"))
                .build();

        server = Server.builder().port(0).handler(router).build();
        server.start();
        port = server.port();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(
            strings = {
                // TE present but chunked is not the final coding → 400 (RFC 9112 §6.3)
                "POST /echo HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: gzip\r\nContent-Length: 5\r\n\r\nhello",
                "POST /echo HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked, gzip\r\nContent-Length: 0\r\n\r\n",
                "POST /echo HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: identity\r\nContent-Length: 5\r\n\r\nhello",
                // two TE headers whose combined final coding is not chunked → 400
                "POST /echo HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\nTransfer-Encoding: gzip\r\nContent-Length: 0\r\n\r\n",
                // TE + CL together is a smuggling signal → reject, never silently prefer one
                "POST /echo HTTP/1.1\r\nHost: localhost\r\nContent-Length: 6\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
                // duplicate CL with different values → 400
                "POST /echo HTTP/1.1\r\nHost: localhost\r\nContent-Length: 5\r\nContent-Length: 10\r\n\r\nhello",
                // a single CL header listing different values → 400
                "POST /echo HTTP/1.1\r\nHost: localhost\r\nContent-Length: 5, 10\r\n\r\nhello",
                // non-canonical CL forms that proxies parse differently → 400
                "POST /echo HTTP/1.1\r\nHost: localhost\r\nContent-Length: +5\r\n\r\nhello",
                "POST /echo HTTP/1.1\r\nHost: localhost\r\nContent-Length: 007\r\n\r\nhello",
                "POST /echo HTTP/1.1\r\nHost: localhost\r\nContent-Length: 5x\r\n\r\nhello",
                // chunked requires HTTP/1.1
                "POST /echo HTTP/1.0\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
            })
    void ambiguousFramingIsRejectedWith400(String rawRequest) {
        String response = RawHttp.sendAndReceive(port, rawRequest);

        assertEquals(400, RawHttp.extractStatusCode(response), "request must be rejected: " + rawRequest);
    }

    /**
     * BUG-20261205-104: a bare CR or a control byte in a framing field, or a field name that is not a token, is
     * refused before any body is read. The parser used to drop a bare CR and {@code trim()} the framing values, so
     * Chappe read a length or a coding that a front proxy reading the head another way did not.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(
            strings = {
                "Content-Length: 4\r2",
                "Transfer-Encoding: chun\rked",
                "\rContent-Length: 42",
                "Content-Length: \u000142\u0000",
                "Content-Length: \u000b5\u000c",
                "Transfer-Encoding: \u000bchunked\u000c",
                "Content-Length\u000b: 5",
            })
    void aBareCrOrAControlByteInTheHeadIsRefused(String field) {
        assertRefusedAlone("POST /echo HTTP/1.1\r\nHost: localhost\r\n" + field + CHUNKED_BODY, 400);
    }

    /**
     * BUG-20261205-104: an empty {@code Transfer-Encoding} value or list element was skipped, and the codings of
     * several lines were joined, where a front proxy may read the first line alone, or refuse the empty one.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(
            strings = {
                "Transfer-Encoding:\r\nTransfer-Encoding: chunked",
                "Transfer-Encoding: chunked\r\nTransfer-Encoding:",
                "Transfer-Encoding: chunked\r\nTransfer-Encoding: chunked",
                "Transfer-Encoding: ,chunked",
                "Transfer-Encoding: chunked ,",
                "Transfer-Encoding: chunked, ,chunked",
                "Transfer-Encoding:",
            })
    void anEmptyOrRepeatedTransferEncodingIsRefused(String fields) {
        assertRefusedAlone("POST /echo HTTP/1.1\r\nHost: localhost\r\n" + fields + CHUNKED_BODY, 400);
    }

    /**
     * BUG-20261205-104: {@code identity} is no transfer coding of RFC 9112 any more; it used to be skipped before
     * {@code chunked}, where a front proxy may refuse the request or frame it another way.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"identity, chunked", "identity,chunked", "IDENTITY, chunked"})
    void aCodingBeforeChunkedIsNotImplemented(String codings) {
        assertRefusedAlone(
                "POST /echo HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: " + codings + CHUNKED_BODY, 501);
    }

    /**
     * BUG-20261205-104: a method is case-sensitive (RFC 9110 §9.1). {@code head} used to be served as {@code HEAD},
     * a response without its body, while a front proxy that knows no {@code head} method waits for that body and
     * takes the next response for it.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"head", "Head", "get"})
    void aMethodInAnotherCaseIsNotImplemented(String method) {
        assertRefusedAlone(method + " /nobody HTTP/1.1\r\nHost: localhost\r\n\r\n", 501);
    }

    /** The end of a request head, then a chunked body of 5 bytes. */
    private static final String CHUNKED_BODY = "\r\n\r\n5\r\nhello\r\n0\r\n\r\n";

    /** Sends {@code request} then a GET on the same connection: only the refusal with {@code status} comes back. */
    private void assertRefusedAlone(String request, int status) {
        String response = RawHttp.sendAndReceive(port, request + "GET /nobody HTTP/1.1\r\nHost: localhost\r\n\r\n");

        assertEquals(status, RawHttp.extractStatusCode(response), "request must be rejected");
        assertFalse(response.contains("no-body-expected"), "the request after it must not be answered");
        assertEquals(1, countOccurrences(response, "HTTP/1.1 "), "exactly one response on the connection");
    }

    /**
     * BUG-20261209-121: a {@code Content-Length} that lists one value several times, on one line or on several, is
     * refused. RFC 9112 §6.3 lets a recipient read it as that value, but a front proxy that reads it as invalid and
     * forwards the request with its own framing disagrees on the length, and the application read the list itself
     * (Foy's {@code getContentLengthLong()} threw {@code NumberFormatException} on {@code 5, 5}). Netty and Jetty
     * refuse it by default.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(
            strings = {
                "Content-Length: 5, 5",
                "Content-Length: 5,5",
                "Content-Length: 5\r\nContent-Length: 5",
                "Content-Length: 5\r\nContent-Length: 5, 5"
            })
    void aContentLengthListingOneValueSeveralTimesIsRefused(String fields) {
        assertRefusedAlone("POST /echo HTTP/1.1\r\nHost: localhost\r\n" + fields + "\r\n\r\nhello", 400);
    }

    /**
     * BUG-20261209-121: a bare LF in the head is refused. It used to end a line, where a front proxy that keeps it in
     * the value, or replaces it with SP, reads one field and frames the request without the {@code Content-Length} or
     * {@code Transfer-Encoding} Chappe read.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(
            strings = {
                "X-A: 1\nContent-Length: 5",
                "X-A: 1\nTransfer-Encoding: chunked",
                "Content-Length: 5\n",
            })
    void aBareLfInTheHeadIsRefused(String fields) {
        assertRefusedAlone("POST /echo HTTP/1.1\r\nHost: localhost\r\n" + fields + CHUNKED_BODY, 400);
    }

    /** A single {@code Content-Length} is read as before. */
    @Test
    void aSingleContentLengthIsAccepted() {
        String response = RawHttp.sendAndReceive(
                port, "POST /echo HTTP/1.1\r\nHost: localhost\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello");

        assertEquals(200, RawHttp.extractStatusCode(response));
        assertEquals("hello", RawHttp.extractBody(response));
    }

    @Test
    void smuggledSecondRequestIsNeverAnswered() {
        // Classic CL.TE payload: the "body" of the first request is a whole second request.
        // The server must answer 400 to the first request and close — never parse the smuggled GET.
        String payload = """
                POST /echo HTTP/1.1\r\n\
                Host: localhost\r\n\
                Content-Length: 44\r\n\
                Transfer-Encoding: chunked\r\n\
                \r\n\
                0\r\n\r\nGET /nobody HTTP/1.1\r\nHost: localhost\r\n\r\n\
                """;
        String response = RawHttp.sendAndReceive(port, payload);

        assertEquals(400, RawHttp.extractStatusCode(response));
        assertFalse(response.contains("no-body-expected"), "the smuggled request must not be answered");
        assertEquals(1, countOccurrences(response, "HTTP/1.1 "), "exactly one response on the connection");
    }

    /**
     * BUG-20261205-85: a chunked body framed otherwise than by RFC 9112 §7.1 (a byte other than CRLF after a chunk's
     * data, a bare LF ending a line, an extension with no chunk size, a bare LF in the trailer section) fails its
     * read and closes the connection. The decoder used to accept each of them, ended the body early and answered
     * the request that followed it, which a front proxy parsing strictly saw as part of the body.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(
            strings = {
                "1\r\naX0\r\n\r\n",
                "1\na\n0\n\n",
                "1\r\na\r\n0\n\n",
                ";x\r\n\r\n",
                "1\r\na\r\n0\r\nX-A: 1\n\n",
                // a trailer section that is not field lines
                "0\r\nGET /x HTTP/1.1\r\n\r\n",
                "0\r\nX-A: 1\r\n folded\r\n\r\n",
                "0\r\nX-A : 1\r\n\r\n",
            })
    void aChunkedBodyNotFramedByCrlfEndsTheConnection(String body) {
        String payload = "POST /echo HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n" + body
                + "GET /nobody HTTP/1.1\r\nHost: localhost\r\n\r\n";
        String response = RawHttp.sendAndReceive(port, payload);

        assertFalse(response.contains("no-body-expected"), "the request after the body must not be answered");
        assertEquals(1, countOccurrences(response, "HTTP/1.1 "), "exactly one response on the connection");
        assertEquals(400, RawHttp.extractStatusCode(response), "a broken body that escapes the handler is a 400");
        assertEquals("close", RawHttp.extractHeader(response, "Connection"), "the response says the connection ends");
    }

    /**
     * A handler that catches the failed read of a malformed body keeps its own response, but the connection still
     * ends after it, and the response says so.
     */
    @Test
    void aHandlerThatCatchesABrokenBodyKeepsItsResponseAndTheConnectionEnds() {
        String response = RawHttp.sendAndReceive(port, brokenBodyTo("/caught"));

        assertEquals(409, RawHttp.extractStatusCode(response));
        assertEquals("Chunk data not followed by CRLF", RawHttp.extractBody(response));
        assertEquals("close", RawHttp.extractHeader(response, "Connection"));
        assertEquals(1, countOccurrences(response, "HTTP/1.1 "), "exactly one response on the connection");
    }

    /** The failure of a malformed body, wrapped in another exception that escapes the handler, is still a 400. */
    @Test
    void aBrokenBodyFailureEscapingTheHandlerWrappedIsA400() {
        String response = RawHttp.sendAndReceive(port, brokenBodyTo("/wrapped"));

        assertEquals(400, RawHttp.extractStatusCode(response));
        assertEquals("close", RawHttp.extractHeader(response, "Connection"));
    }

    /**
     * A handler that caught the failure of a malformed body, then failed for another reason, gets the usual 500: the
     * bug of the application is not hidden behind a 400 of the client. The connection still ends.
     */
    @Test
    void anUnrelatedFailureAfterABrokenBodyIsStillA500() {
        String response = RawHttp.sendAndReceive(port, brokenBodyTo("/caught-then-failed"));

        assertEquals(500, RawHttp.extractStatusCode(response));
        assertEquals("close", RawHttp.extractHeader(response, "Connection"));
        assertEquals(1, countOccurrences(response, "HTTP/1.1 "), "exactly one response on the connection");
    }

    /** A chunked POST to {@code path} with a byte other than CRLF after its chunk's data, then a pipelined GET. */
    private static String brokenBodyTo(String path) {
        return """
                POST %s HTTP/1.1\r\n\
                Host: localhost\r\n\
                Transfer-Encoding: chunked\r\n\
                \r\n\
                1\r\naX0\r\n\r\n\
                GET /nobody HTTP/1.1\r\nHost: localhost\r\n\r\n\
                """.formatted(path);
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) {
            count++;
        }
        return count;
    }
}

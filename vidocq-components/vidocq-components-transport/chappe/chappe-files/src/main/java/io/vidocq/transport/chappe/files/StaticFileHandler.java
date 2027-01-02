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
package io.vidocq.transport.chappe.files;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

import io.vidocq.transport.chappe.api.AcceptEncoding;
import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Filter;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.MimeTypes;
import io.vidocq.transport.chappe.api.OpenFile;
import io.vidocq.transport.chappe.api.OpenFiles;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.api.settings.MountSettings;

/**
 * Static file handler with fallback chain, classpath support, and in-memory cache.
 *
 * <pre>{@code
 * // Simple filesystem
 * StaticFileHandler.of(Path.of("./public"))
 *
 * // Builder with fallback chain
 * StaticFileHandler.builder()
 *     .addPath(Path.of("./public"))              // filesystem first
 *     .addClasspath("static")                     // then classpath
 *     .addClasspath("META-INF/resources")         // then META-INF
 *     .cacheInMemory(true)                        // cache small resources
 *     .cacheControl("max-age=3600")               // Cache-Control header
 *     .indexFile("index.html")                    // index file for directories
 *     .build()
 * }</pre>
 */
public final class StaticFileHandler implements Handler {

    private static final DateTimeFormatter IMF_FIXDATE = DateTimeFormatter.ofPattern(
                    "EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .withZone(ZoneOffset.UTC);

    private static final int MAX_CACHE_ENTRY_SIZE = 64 * 1024; // max 64 KB per entry

    /** Most files the in-memory cache holds; a file past it is served from its source (BUG-20261210-2). */
    static final int MAX_CACHE_ENTRIES = 1024;

    /** Most bytes the in-memory cache holds; a file past it is served from its source (BUG-20261210-2). */
    static final long MAX_CACHE_BYTES = 16L * 1024 * 1024;

    private static final String CONTENT_TYPE = "Content-Type";
    private static final String CACHE_CONTROL = "Cache-Control";
    private static final String LAST_MODIFIED = "Last-Modified";
    private static final String VARY = "Vary";
    private static final String ETAG = "ETag";
    private static final String ACCEPT_ENCODING = "Accept-Encoding";

    /** A pre-compressed sidecar: the coding a client must accept, and the suffix of its file. */
    private record Sidecar(String encoding, String suffix) {}

    /** Tried in this order: Brotli, then gzip. An array, so that a request iterates without allocating. */
    private static final Sidecar[] SIDECARS = {new Sidecar("br", ".br"), new Sidecar("gzip", ".gz")};

    private final List<ResourceSource> sources;
    private final List<String> indexFiles;
    private final String cacheControl;

    @SuppressWarnings("UnusedVariable") // exposed through Builder.cacheInMemory(); the cache itself is the field below
    private final boolean cacheInMemory;

    private final String notFoundFile;
    private final String spaFallback;
    private final boolean preferPrecompressed;
    private final boolean cleanUrls;
    private final ConcurrentHashMap<String, CachedResource> cache;

    /** Guards the additions to {@link #cache} and {@link #cachedBytes}; a lookup takes no lock. */
    private final ReentrantLock cacheLock = new ReentrantLock();

    /** The bytes {@link #cache} holds, under {@link #cacheLock}. */
    private long cachedBytes;

    /**
     * The {@code ETag} of each sidecar of at most {@link #MAX_HASHED_SIDECAR_BYTES} served, a hash of its bytes, read
     * once per size and modification time, keyed by the file the request found, not by its spelling; at most {@link
     * #sidecarTagLimit} entries, past which a sidecar is tagged without being read (BUG-20261211-53).
     */
    private final ConcurrentHashMap<String, SidecarTag> sidecarTags = new ConcurrentHashMap<>();

    /** Most sidecar tags {@link #sidecarTags} holds by default: a hundred bytes or so each. */
    static final int MAX_SIDECAR_TAGS = 10_000;

    /**
     * The largest sidecar whose bytes are hashed for its tag, on the first request of it: a larger one is tagged by its
     * time and size, so that no request costs the read of a large file.
     */
    static final int MAX_HASHED_SIDECAR_BYTES = 1024 * 1024;

    private final int sidecarTagLimit;

    /** The sidecars read for their tag, for the tests: each is read once while its tag is kept. */
    private final LongAdder sidecarHashes = new LongAdder();

    private StaticFileHandler(Builder builder) {
        this.sidecarTagLimit = builder.sidecarTagLimit;
        this.sources = List.copyOf(builder.sources);
        this.indexFiles = builder.indexFiles;
        this.cacheControl = builder.cacheControl;
        this.cacheInMemory = builder.cacheInMemory;
        this.notFoundFile = builder.notFoundFile;
        this.spaFallback = builder.spaFallback;
        this.preferPrecompressed = builder.preferPrecompressed;
        this.cleanUrls = builder.cleanUrls;
        this.cache = builder.cacheInMemory ? new ConcurrentHashMap<>() : null;
    }

    // -- Simple factories --

    /** Serves files from a filesystem directory. */
    public static Handler of(Path root) {
        return builder().addPath(root).build();
    }

    /** Serves files from a directory with a custom index file. */
    public static Handler of(Path root, String indexFile) {
        return builder().addPath(root).indexFile(indexFile).build();
    }

    /**
     * The handler of a mount of type {@value MountSettings#STATIC}: the files of {@code .classpath}, a directory of the
     * class path, or of {@code .filesystem}, a directory, one of the two; {@code .index} (default {@code index.html}),
     * {@code .clean-urls}, {@code .cache-control} and {@code .cache-in-memory} as {@link Builder} takes them.
     *
     * @throws IllegalStateException    when both of {@code .classpath} and {@code .filesystem} are set, or neither
     * @throws IllegalArgumentException when a flag is neither true nor false
     */
    public static Handler of(MountSettings mount) {
        Builder files = builder()
                .indexFile(mount.value("index").orElse("index.html"))
                .cleanUrls(mount.flag("clean-urls", false));
        Optional<String> classpath = mount.value("classpath");
        Optional<String> filesystem = mount.value("filesystem");
        if (classpath.isPresent() && filesystem.isPresent()) {
            throw new IllegalStateException(
                    "Mount '" + mount.name() + "' declares both classpath and filesystem — pick one.");
        }
        if (classpath.isEmpty() && filesystem.isEmpty()) {
            throw new IllegalStateException("Mount '" + mount.name() + "' (type=static) requires either "
                    + mount.keyName("classpath") + " or .filesystem");
        }
        classpath.ifPresent(files::addClasspath);
        filesystem.ifPresent(directory -> files.addPath(Path.of(directory)));
        mount.value("cache-control").ifPresent(files::cacheControl);
        files.cacheInMemory(mount.flag("cache-in-memory", false));
        return files.build();
    }

    /** Creates a builder for advanced configuration. */
    public static Builder builder() {
        return new Builder();
    }

    // -- Handler --

    @Override
    public Response handle(Request request) throws Exception {
        if (request.method() != HttpMethod.GET && request.method() != HttpMethod.HEAD) {
            return Response.of(StatusCode.METHOD_NOT_ALLOWED);
        }

        String requestPath = request.pathInfo();
        if (requestPath.contains("..") || requestPath.contains("\0")) {
            return Response.of(StatusCode.FORBIDDEN);
        }

        // Every source resolves the canonical path: an alias (/./a.js, //a.js) finds the file the path finds, in the
        // same source, and the cache entry of the path (BUG-20261210-2).
        String relative = canonicalPath(requestPath);

        // Whether the answer depends on Accept-Encoding, a sidecar or not: every answer of the path says so, a fallback
        // as well, or a shared cache serves it to a client that accepts the sidecar (BUG-20261211-16).
        boolean varies = mayServePrecompressed(relative);
        Response response;
        try {
            response = servePrecompressed(request, relative);
            if (response == null) response = serveFromSources(request, relative, varies);
            if (response == null) response = serveCleanUrl(request, relative, varies);
            if (response == null) response = serveConfiguredFallback(request, varies);
        } catch (NoFreePlaceException _) {
            // Every file the connection or the server may hold open is: answer at once, holding nothing, instead of
            // queueing the request behind the files of slow clients (BUG-20270102-06).
            return Response.builder()
                    .status(StatusCode.SERVICE_UNAVAILABLE)
                    .header("Retry-After", "1")
                    .build();
        }
        if (response != null) return response;
        var notFound = Response.builder().status(StatusCode.NOT_FOUND);
        if (varies) notFound.header(VARY, ACCEPT_ENCODING);
        return notFound.build();
    }

    /** Thrown when a file could not be opened because the connection or the server holds as many open as it may. */
    private static final class NoFreePlaceException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        NoFreePlaceException() {
            super(null, null, false, false);
        }
    }

    /** Precompression: tries .br then .gz if the client accepts them; {@code null} when none applies. */
    private Response servePrecompressed(Request request, String relative) {
        if (!mayServePrecompressed(relative)) return null;
        String acceptEnc = request.header(ACCEPT_ENCODING).orElse(null);
        for (var sidecar : SIDECARS) {
            if (AcceptEncoding.accepts(acceptEnc, sidecar.encoding())) {
                var resource = resolveFirst(relative + sidecar.suffix(), request);
                if (resource != null) {
                    return serveEncoded(request, resource, relative + sidecar.suffix(), sidecar.encoding());
                }
            }
        }
        return null;
    }

    /**
     * The in-memory cache, then the sources in order (fallback chain); {@code null} when nothing matches. The cache
     * is keyed by the canonical path, which {@link #handle} resolves: {@code /./a.js} and {@code //a.js} find the
     * entry of {@code /a.js} (BUG-20261210-2).
     */
    private Response serveFromSources(Request request, String relative, boolean varies) throws IOException {
        if (cache != null) {
            var cached = cache.get(relative);
            if (cached != null) {
                return serveCached(request, cached, varies);
            }
        }
        var resource = resolveFirst(relative, request);
        if (resource == null) return null;
        var cached = cache != null ? cacheResource(relative, resource) : null;
        if (cached == null) return serveResource(request, resource, StatusCode.OK, varies);
        resource.close(); // read into the cache: the answer comes from memory
        return serveCached(request, cached, varies);
    }

    /**
     * Whether a request of {@code relative} may be answered with a pre-compressed sidecar, depending on its {@code
     * Accept-Encoding}: its answer without one then varies on that field too, 200 and 304 alike (RFC 9110 §12.5.5,
     * §15.4.5, BUG-20261210-142).
     */
    private boolean mayServePrecompressed(String relative) {
        return preferPrecompressed && !relative.isEmpty() && !relative.endsWith("/");
    }

    /**
     * A request path relative to the sources, without its empty and {@code .} segments, a trailing slash kept for a
     * folder: {@code /./a.js}, {@code //a.js} and {@code /a.js} all give {@code a.js}. {@code ..} never gets here:
     * {@link #handle} refuses it.
     */
    static String canonicalPath(String relative) {
        if (isCanonical(relative)) return relative;
        var key = new StringBuilder(relative.length());
        int start = 0;
        int slash;
        do {
            slash = relative.indexOf('/', start);
            int end = slash < 0 ? relative.length() : slash;
            if (!isEmptyOrDot(relative, start, end)) {
                if (!key.isEmpty()) key.append('/');
                key.append(relative, start, end);
            }
            start = end + 1;
        } while (slash >= 0);
        if (!key.isEmpty() && namesAFolder(relative)) key.append('/');
        return key.toString();
    }

    /** Whether a relative path holds no empty segment but a trailing one, and no {@code .} segment. */
    private static boolean isCanonical(String relative) {
        return !relative.startsWith("/")
                && !relative.contains("//")
                && !relative.startsWith("./")
                && !relative.contains("/./")
                && !relative.endsWith("/.")
                && !relative.equals(".");
    }

    private static boolean isEmptyOrDot(String path, int start, int end) {
        return end == start || (end == start + 1 && path.charAt(start) == '.');
    }

    /** Whether a relative path ends as a folder does: with a slash, or a {@code .} segment. */
    private static boolean namesAFolder(String relative) {
        return relative.endsWith("/") || relative.endsWith("/.");
    }

    /**
     * Clean URLs ("pretty URLs", GitHub Pages / Netlify style): an extensionless request
     * (e.g. /admin or /admin/) resolves to its .html sibling (admin.html) once no file or
     * directory index matched. Lets a multi-page build expose /admin without the .html suffix
     * and without a per-app redirect. Skipped when the last path segment already carries an
     * extension, so /style.css is never looked up as /style.css.html.
     */
    private Response serveCleanUrl(Request request, String relative, boolean varies) {
        if (!cleanUrls) return null;
        String candidate = relative.endsWith("/") ? relative.substring(0, relative.length() - 1) : relative;
        if (candidate.isEmpty() || !lastSegmentHasNoExtension(candidate)) return null;
        var resource = resolveFirst(candidate + ".html", request);
        return resource != null ? serveResource(request, resource, StatusCode.OK, varies) : null;
    }

    /** The SPA fallback (200) or the 404 page, whichever is configured; {@code null} otherwise. */
    private Response serveConfiguredFallback(Request request, boolean varies) {
        if (spaFallback != null) return serveFallback(request, spaFallback, StatusCode.OK, varies);
        if (notFoundFile != null) return serveFallback(request, notFoundFile, StatusCode.NOT_FOUND, varies);
        return null;
    }

    /**
     * The first source holding the path, or {@code null}. A file of the filesystem is opened here, and counted in the
     * places of {@code request} from now until the resource is closed or its body released.
     *
     * @throws NoFreePlaceException when the file exists and no place is free to open it
     */
    private ResolvedResource resolveFirst(String path, Request request) {
        OpenFiles files = request.openFiles();
        for (var source : sources) {
            var resource = source.resolve(path, indexFiles, files);
            if (resource != null) {
                return resource;
            }
        }
        return null;
    }

    /**
     * Serves a pre-compressed sidecar: Content-Type based on original extension, adds Content-Encoding + Vary. It is
     * validated as a file is, by its {@code Last-Modified} and an {@code ETag} of its own, and a conditional request of
     * it gets {@code 304}; it got the whole sidecar again (BUG-20261211-18). The {@code 304} keeps {@code
     * Content-Encoding}, which guides the update of a stored response (RFC 9110 §15.4.5) and tells {@link Filter#gzip()}
     * the response is coded already: the filter weakened the tag of the {@code 304} as for its own compression
     * (BUG-20261211-52).
     */
    private Response serveEncoded(Request request, ResolvedResource resource, String sidecarPath, String encoding) {
        try {
            String etag = sidecarEtag(resource, encoding);
            boolean notModified = notModified(request, etag, resource.lastModified());
            var builder = Response.builder().status(notModified ? StatusCode.NOT_MODIFIED : StatusCode.OK);
            String original = sidecarPath.substring(0, sidecarPath.lastIndexOf('.'));
            if (!notModified) builder.header(CONTENT_TYPE, MimeTypes.detect(original));
            builder.header("Content-Encoding", encoding);
            if (etag != null) builder.header(ETAG, etag);
            if (resource.lastModified() != null) {
                builder.header(LAST_MODIFIED, IMF_FIXDATE.format(resource.lastModified()));
            }
            addCachingHeaders(builder, true);
            return withBody(builder, resource, notModified);
        } catch (RuntimeException e) {
            resource.close();
            throw e;
        }
    }

    /**
     * The {@code ETag} of a sidecar. One of at most {@link #MAX_HASHED_SIDECAR_BYTES} is tagged by a hash of its bytes
     * and its coding, as a cached file is: made of its time and size alone, the tag stayed the same for other bytes of
     * the same size and second, which a jar built with a fixed {@code outputTimestamp} gives every release. Its bytes
     * are read once per size and time it shows, by one request while those that ask at the same time wait for it, and
     * the tag is kept under the file the request found, whatever its spelling. A larger sidecar, one whose bytes cannot
     * be read, and any sidecar once {@link #sidecarTagLimit} tags are kept, are tagged by their time, size and coding
     * without a byte read: a request never pays for reading a large file, nor for reading one again (BUG-20261211-53).
     */
    private String sidecarEtag(ResolvedResource resource, String encoding) {
        long size = resource.size();
        if (size < 0 || size > MAX_HASHED_SIDECAR_BYTES) return timeAndSizeTag(resource, encoding);
        SidecarTag tag = sidecarTags.compute(resource.identity(), (_, known) -> {
            if (known != null && known.matches(resource)) return known;
            if (known == null && sidecarTags.size() >= sidecarTagLimit) return null;
            String hash = contentHash(resource);
            return hash == null
                    ? null
                    : new SidecarTag(size, resource.lastModified(), "\"" + hash + "-" + encoding + "\"");
        });
        return tag != null ? tag.etag() : timeAndSizeTag(resource, encoding);
    }

    /**
     * The tag of a sidecar that is not read: its modification time, its size and its coding; {@code null} when either
     * is unknown. A rewrite of the same size within the same second keeps it.
     */
    private static String timeAndSizeTag(ResolvedResource resource, String encoding) {
        if (resource.lastModified() == null || resource.size() < 0) return null;
        return "\"" + Long.toHexString(resource.lastModified().toEpochMilli()) + "-" + Long.toHexString(resource.size())
                + "-" + encoding + "\"";
    }

    /** The sidecars read for their tag since the handler was built. */
    long sidecarHashes() {
        return sidecarHashes.sum();
    }

    /** The sidecar tags the handler keeps. */
    int sidecarTagCount() {
        return sidecarTags.size();
    }

    /** The hash of the bytes of {@code resource}, as {@link #computeEtag} gives it; {@code null} when unreadable. */
    private String contentHash(ResolvedResource resource) {
        sidecarHashes.increment();
        MessageDigest digest = tagDigest();
        try (InputStream in = resource.inputStream()) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) digest.update(buffer, 0, n);
            return tagOf(digest);
        } catch (IOException | UncheckedIOException _) {
            return null;
        }
    }

    /** The tag of a sidecar, for the size and modification time it had when it was read. */
    private record SidecarTag(long size, Instant lastModified, String etag) {
        boolean matches(ResolvedResource resource) {
            return size == resource.size() && Objects.equals(lastModified, resource.lastModified());
        }
    }

    /** True when the last path segment has no {@code .ext} suffix (so it is a candidate for clean-URL .html resolution). */
    private static boolean lastSegmentHasNoExtension(String path) {
        int slash = path.lastIndexOf('/');
        String segment = slash < 0 ? path : path.substring(slash + 1);
        return segment.indexOf('.') < 0;
    }

    private Response serveFallback(Request request, String fallbackPath, StatusCode status, boolean varies) {
        String fb = fallbackPath.startsWith("/") ? fallbackPath.substring(1) : fallbackPath;
        var resource = resolveFirst(fb, request);
        return resource != null ? serveResource(request, resource, status, varies) : null;
    }

    // -- Serve helpers --

    /**
     * A file served from its source, validated by its {@code Last-Modified}. The {@code 304} carries what its {@code
     * 200} would: {@code Last-Modified}, its only validator, {@code Cache-Control} and {@code Vary} (RFC 9110 §15.4.5,
     * BUG-20261210-142).
     */
    private Response serveResource(Request request, ResolvedResource resource, StatusCode status, boolean varies) {
        try {
            boolean notModified = StatusCode.OK.equals(status) && notModified(request, null, resource.lastModified());
            var builder = Response.builder().status(notModified ? StatusCode.NOT_MODIFIED : status);
            if (!notModified) builder.header(CONTENT_TYPE, MimeTypes.detect(resource.name()));
            if (resource.lastModified() != null) {
                builder.header(LAST_MODIFIED, IMF_FIXDATE.format(resource.lastModified()));
            }
            addCachingHeaders(builder, varies);
            return withBody(builder, resource, notModified);
        } catch (RuntimeException e) {
            resource.close();
            throw e;
        }
    }

    /**
     * The response with the body of {@code resource}, which then owns the file it holds open and closes it when it is
     * released; with none for a {@code 304}, and the file closed at once.
     */
    private static Response withBody(Response.Builder builder, ResolvedResource resource, boolean notModified) {
        if (notModified) {
            resource.close();
        } else {
            builder.body(resource.toBody());
        }
        return builder.build();
    }

    /**
     * Whether a {@code GET} of a file tagged {@code etag} ({@code null} for none) and modified at {@code lastModified}
     * ({@code null} when unknown) gets {@code 304}. {@code If-None-Match} decides when the request has one, every line
     * of it counting as one list (RFC 9110 §5.3): {@code If-Modified-Since} is then ignored (§13.1.3); it was read as
     * well, so a tag that did not match got {@code 304} for its date (BUG-20261211-18).
     */
    private static boolean notModified(Request request, String etag, Instant lastModified) {
        List<String> inm = request.headers().all("If-None-Match");
        if (!inm.isEmpty()) return noneMatchHolds(String.join(",", inm), etag);
        return notModifiedSince(request, lastModified);
    }

    /**
     * Whether {@code If-Modified-Since} holds a date {@code lastModified} is not after; never when the request has
     * none, nor when it cannot be parsed (RFC 9110 §13.1.3), nor for a file of no known date. Only for an OK answer:
     * fallbacks always serve fresh.
     */
    private static boolean notModifiedSince(Request request, Instant lastModified) {
        if (lastModified == null) return false;
        String ims = request.header("If-Modified-Since").orElse(null);
        if (ims == null) return false;
        try {
            Instant clientTime = ZonedDateTime.parse(ims, IMF_FIXDATE).toInstant();
            return !lastModified.isAfter(clientTime);
        } catch (Exception _) {
            return false; // Malformed If-Modified-Since — ignore and serve resource (RFC 9110 §13.1.3)
        }
    }

    /** {@code Cache-Control} when one is set, and {@code Vary: Accept-Encoding} when the answer {@code varies}. */
    private void addCachingHeaders(Response.Builder builder, boolean varies) {
        if (cacheControl != null) builder.header(CACHE_CONTROL, cacheControl);
        if (varies) builder.header(VARY, ACCEPT_ENCODING);
    }

    /**
     * Whether {@code If-None-Match} names {@code etag}, by the weak comparison RFC 9110 §13.1.2 asks for: {@code *}, or
     * an element equal to it once a {@code W/} prefix is set aside. {@link Filter#gzip()} sends the tag weak, and a
     * client gives back that weak tag (BUG-20261210-71). Chappe's tags hold no comma. A file of no tag ({@code etag}
     * {@code null}) matches {@code *} alone.
     */
    static boolean noneMatchHolds(String ifNoneMatch, String etag) {
        String opaque = etag == null ? null : withoutWeakPrefix(etag);
        for (String element : ifNoneMatch.split(",", -1)) {
            String tag = element.strip();
            if (tag.equals("*") || withoutWeakPrefix(tag).equals(opaque)) return true;
        }
        return false;
    }

    private static String withoutWeakPrefix(String tag) {
        return tag.startsWith("W/") ? tag.substring(2) : tag;
    }

    /**
     * A file served from the cache, validated by its {@code ETag}. Every {@code If-None-Match} line counts, as one list
     * (RFC 9110 §5.3). The {@code 304} carries what its {@code 200} would: {@code ETag}, {@code Cache-Control} and
     * {@code Vary} (RFC 9110 §15.4.5, BUG-20261210-142).
     */
    private Response serveCached(Request request, CachedResource cached, boolean varies) {
        boolean notModified = notModified(request, cached.etag, null); // no date: If-None-Match alone
        var builder = Response.builder().status(notModified ? StatusCode.NOT_MODIFIED : StatusCode.OK);
        if (!notModified) builder.header(CONTENT_TYPE, cached.contentType);
        builder.header(ETAG, cached.etag);
        addCachingHeaders(builder, varies);
        if (!notModified) builder.body(Body.of(cached.data));
        return builder.build();
    }

    /**
     * The resource read into a cache entry, kept under {@code key} while the cache has room for it; {@code null},
     * nothing read, when it is larger than an entry may be or the cache is full: it is then served from its source.
     */
    private CachedResource cacheResource(String key, ResolvedResource resource) throws IOException {
        long size = resource.size();
        if (size < 0 || size > MAX_CACHE_ENTRY_SIZE || !cacheHasRoomFor(size)) return null;
        byte[] data;
        try (var is = resource.inputStream()) {
            data = is.readAllBytes();
        } catch (IOException | RuntimeException e) {
            resource.close();
            throw e;
        }
        String etag = "\"" + computeEtag(data) + "\"";
        String contentType = MimeTypes.detect(resource.name());
        var cached = new CachedResource(data, contentType, etag);
        cacheLock.lock();
        try {
            var existing = cache.get(key);
            if (existing != null) return existing;
            // Filled by another request since the check above: served from memory this once, not kept.
            if (!cacheHasRoomFor(data.length)) return cached;
            cache.put(key, cached);
            cachedBytes += data.length;
        } finally {
            cacheLock.unlock();
        }
        return cached;
    }

    /** Whether the cache may take one more entry of {@code size} bytes. */
    private boolean cacheHasRoomFor(long size) {
        cacheLock.lock();
        try {
            return cache.size() < MAX_CACHE_ENTRIES && cachedBytes + size <= MAX_CACHE_BYTES;
        } finally {
            cacheLock.unlock();
        }
    }

    /** The tag of a cached file: the first 8 bytes of the SHA-256 of its bytes, in hex. */
    private static String computeEtag(byte[] data) {
        MessageDigest digest = tagDigest();
        digest.update(data);
        return tagOf(digest);
    }

    /**
     * The digest of the tags of files and sidecars: SHA-256, which every Java platform has. A tag names bytes, it
     * protects nothing, but a weaker digest is flagged by a security review whatever it serves.
     */
    private static MessageDigest tagDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every Java platform", e);
        }
    }

    /** The first 8 bytes of the digest, in hex: 16 digits, short enough for a tag, ample to tell versions apart. */
    private static String tagOf(MessageDigest digest) {
        return HexFormat.of().formatHex(digest.digest(), 0, 8);
    }

    // -- Internal types --

    /** A file held in memory. A class and not a record: its array would give the record an equality it never uses. */
    private static final class CachedResource {
        private final byte[] data;
        private final String contentType;
        private final String etag;

        private CachedResource(byte[] data, String contentType, String etag) {
            this.data = data;
            this.contentType = contentType;
            this.etag = etag;
        }
    }

    /** Resolved resource from a source. */
    private record ResolvedResource(
            String identity, // the file found, whatever the spelling of the request: real path, or resource name
            String name,
            long size,
            Instant lastModified,
            java.util.function.Supplier<InputStream> streamSupplier,
            OpenFile file) {
        /** A stream of the bytes; for a file, one of the descriptor it holds open, which closing it leaves open. */
        InputStream inputStream() {
            return file != null ? file.inputStream() : streamSupplier.get();
        }

        /** The body; for a file, one that sends the descriptor held open and closes it when it is released. */
        Body toBody() {
            return file != null ? file.body() : Body.of(streamSupplier.get(), size);
        }

        /** Closes the file held open, once; nothing for a resource of the class path. */
        void close() {
            if (file != null) file.close();
        }
    }

    /** Resource source (filesystem or classpath). */
    private sealed interface ResourceSource {
        /**
         * The resource of {@code relative}, or {@code null}; a file of the filesystem comes open, counted in {@code
         * files}.
         *
         * @throws NoFreePlaceException when the file exists and {@code files} has no place free for it
         */
        ResolvedResource resolve(String relative, List<String> indexFiles, OpenFiles files);
    }

    /**
     * Filesystem source. A file is opened once, right after its path was checked to lie under the root, on its real
     * path and without following a link at its last segment: its size, its bytes (cache, tag) and its body all come
     * from that descriptor, so a file replaced by a link afterwards is not the one that is served (BUG-20270102-06).
     * A link inside the root that points inside it is served, as before.
     */
    private record PathSource(Path root) implements ResourceSource {
        @Override
        public ResolvedResource resolve(String relative, List<String> indexFiles, OpenFiles files) {
            try {
                Path rootReal = root.toRealPath();
                Path file = root.resolve(relative).normalize();
                if (!file.startsWith(root)) return null;

                if (Files.isDirectory(file)) {
                    file = firstIndex(file, indexFiles);
                }
                if (file == null || !Files.isRegularFile(file)) return null;
                // The lexical check above does not follow symlinks: a link inside the root must not
                // expose a file outside of it, so compare canonical paths (security audit F-08).
                Path real = file.toRealPath();
                if (!real.startsWith(rootReal)) return null;
                return open(real, file.getFileName().toString(), files);
            } catch (IOException _) {
                return null;
            }
        }

        /** Opens {@code real}, and reads what the answer says of the file: its size from the descriptor. */
        private static ResolvedResource open(Path real, String name, OpenFiles files) throws IOException {
            Instant lastMod = Files.getLastModifiedTime(real, LinkOption.NOFOLLOW_LINKS)
                    .toInstant()
                    .truncatedTo(ChronoUnit.SECONDS);
            OpenFile open;
            try {
                open = OpenFile.open(real, files);
            } catch (OpenFiles.ExhaustedException _) {
                throw new NoFreePlaceException();
            }
            return new ResolvedResource(real.toString(), name, open.size(), lastMod, null, open);
        }

        /** The first index file the directory holds, or {@code null}. */
        private static Path firstIndex(Path directory, List<String> indexFiles) {
            for (String indexFile : indexFiles) {
                Path index = directory.resolve(indexFile);
                if (Files.isRegularFile(index)) return index;
            }
            return null;
        }
    }

    /**
     * Classpath source (jar, module, classpath directory). It owns the index it reads through its
     * loader, so the index goes with the handler and nothing keeps the loader after it (CHAPPE-061).
     */
    private record ClasspathSource(ClassLoader loader, String basePath, StaticIndex index) implements ResourceSource {

        /** The separator of class loader resource names: always a slash, whatever the platform. */
        private static final String SEPARATOR = "/";

        ClasspathSource(ClassLoader loader, String basePath) {
            this(loader, basePath, new StaticIndex(loader));
        }

        /**
         * The file of a request path, or the first index file of the folder it names: looked up in the index built by
         * chappe-static-index-maven-plugin, then by URL.
         */
        @Override
        public ResolvedResource resolve(String relative, List<String> indexFiles, OpenFiles files) {
            String name = basePath.isEmpty() ? relative : basePath + SEPARATOR + relative;
            ResolvedResource indexed = firstMatch(name, relative, indexFiles, this::fileByIndex);
            return indexed != null ? indexed : firstMatch(name, relative, indexFiles, this::fileByUrl);
        }

        private static ResolvedResource firstMatch(
                String name, String relative, List<String> indexFiles, Function<String, ResolvedResource> lookup) {
            if (!relative.isEmpty() && !relative.endsWith(SEPARATOR)) {
                ResolvedResource file = lookup.apply(name);
                if (file != null) return file;
            }
            for (String indexFile : indexFiles) {
                ResolvedResource file = lookup.apply(indexOf(name, indexFile));
                if (file != null) return file;
            }
            return null;
        }

        /**
         * Fast path: entry precomputed at build time by chappe-static-index-maven-plugin.
         * Skips URLConnection.openConnection() entirely, everything is already known.
         */
        private ResolvedResource fileByIndex(String path) {
            IndexedEntry idx = index.lookup(path);
            if (idx == null) return null;
            Instant lastMod =
                    idx.mtime() > 0 ? Instant.ofEpochMilli(idx.mtime()).truncatedTo(ChronoUnit.SECONDS) : null;
            return new ResolvedResource(
                    path,
                    lastSegment(path),
                    idx.size(),
                    lastMod,
                    () -> {
                        InputStream in = loader.getResourceAsStream(path);
                        if (in == null)
                            throw new UncheckedIOException(new IOException("Indexed resource vanished: " + path));
                        return in;
                    },
                    null);
        }

        /** Slow path, outside the index: {@code null} when the resource does not exist or is a folder. */
        private ResolvedResource fileByUrl(String path) {
            URL url = loader.getResource(path);
            if (url == null) return null;
            URLConnection conn = null;
            boolean connected = false;
            try {
                conn = url.openConnection();
                conn.setUseCaches(false); // avoids lock contention on jar files
                // A jar connection connects to tell a folder, unless the URL already names one.
                connected = conn instanceof JarURLConnection && !url.getPath().endsWith(SEPARATOR);
                if (isFolder(url, conn)) return null;
                connected = true; // reading the metadata connects
                long size = conn.getContentLengthLong();
                long lastMod = conn.getLastModified();
                Instant lastModified =
                        lastMod > 0 ? Instant.ofEpochMilli(lastMod).truncatedTo(ChronoUnit.SECONDS) : null;

                return new ResolvedResource(
                        url.toExternalForm(),
                        lastSegment(path),
                        size,
                        lastModified,
                        () -> {
                            try {
                                return url.openStream();
                            } catch (IOException e) {
                                throw new UncheckedIOException(e);
                            }
                        },
                        null); // no open file for classpath (no zero-copy)
            } catch (IOException _) {
                return null;
            } finally {
                release(conn, connected);
            }
        }

        /**
         * Gives back what the connection of a lookup holds. Without cache, a jar connection opens a jar file of its own
         * and a file connection opens the file as it connects; both close only with the stream they hand out, which
         * the lookup never asks for, so each lookup left a descriptor open until the garbage collector came by
         * (BUG-20261213-10). The body is read through a connection of its own.
         *
         * @param connected whether the lookup connected: a connection that never did holds nothing, and asking it for
         *     its jar file or stream would open one just to close it
         */
        private static void release(URLConnection conn, boolean connected) {
            if (conn == null || !connected) return;
            try {
                if (conn instanceof JarURLConnection jar) {
                    if (!jar.getUseCaches()) jar.getJarFile().close(); // a cached jar file is shared: never closed
                } else {
                    conn.getInputStream().close();
                }
            } catch (IOException | RuntimeException _) {
                // nothing was opened, or it is already gone
            }
        }

        /**
         * Whether a class loader answered with a folder: an empty entry in a jar, a listing on disk, of another
         * length than the connection announces. The URL ends with a slash when the folder is in a named module,
         * not when it is on the class path (BUG-20261205-10).
         */
        private static boolean isFolder(URL url, URLConnection conn) throws IOException {
            if (url.getPath().endsWith(SEPARATOR)) return true;
            if (conn instanceof JarURLConnection jar) {
                var entry = jar.getJarEntry();
                return entry != null && entry.isDirectory();
            }
            if (!"file".equals(url.getProtocol())) return false;
            try {
                return Files.isDirectory(Path.of(url.toURI()));
            } catch (URISyntaxException | IllegalArgumentException _) {
                return false; // a URL that is no path of this file system: served as it was found
            }
        }

        /** The index file of a directory resource name. */
        private static String indexOf(String directory, String indexFile) {
            return directory.isEmpty() || directory.endsWith(SEPARATOR)
                    ? directory + indexFile
                    : directory + SEPARATOR + indexFile;
        }

        private static String lastSegment(String path) {
            int slash = path.lastIndexOf('/');
            return slash < 0 ? path : path.substring(slash + 1);
        }
    }

    /** Classpath resource metadata pre-computed by the Maven plugin. */
    private record IndexedEntry(long size, long mtime, String mime, String etag) {}

    /**
     * The index of one class loader, read from {@code META-INF/chappe-static-index.properties} at
     * the first lookup of the source that owns it. Absent ⇒ empty map ⇒ fallback to the classic
     * runtime path lookup (no regression).
     *
     * <p>One per classpath source, never a static: a static map of the loaders kept every loader
     * that had served a file for the life of the JVM, and with it the application a host had
     * replaced (CHAPPE-061).
     */
    private static final class StaticIndex {
        private static final String RESOURCE = "META-INF/chappe-static-index.properties";

        private final ClassLoader loader;

        /** The entries, once read. Two first lookups at once may both read them: they read the same. */
        private final AtomicReference<Map<String, IndexedEntry>> entries = new AtomicReference<>();

        StaticIndex(ClassLoader loader) {
            this.loader = loader == null ? ClassLoader.getSystemClassLoader() : loader;
        }

        IndexedEntry lookup(String path) {
            Map<String, IndexedEntry> read = entries.get();
            if (read == null) {
                read = load(loader);
                entries.set(read);
            }
            return read.get(path);
        }

        private static Map<String, IndexedEntry> load(ClassLoader loader) {
            Map<String, IndexedEntry> merged = new HashMap<>();
            try {
                Enumeration<URL> urls = loader.getResources(RESOURCE);
                if (!urls.hasMoreElements()) return Collections.emptyMap();
                for (URL url : Collections.list(urls)) {
                    loadInto(url, merged);
                }
            } catch (IOException _) {
                return Collections.emptyMap();
            }
            return merged.isEmpty() ? Collections.emptyMap() : Map.copyOf(merged);
        }

        /** Adds the entries of one index file; an entry already present (an earlier file) wins. */
        private static void loadInto(URL url, Map<String, IndexedEntry> merged) throws IOException {
            Properties p = new Properties();
            try (InputStream in = url.openStream()) {
                p.load(in);
            }
            for (String key : p.stringPropertyNames()) {
                IndexedEntry entry = parseEntry(p.getProperty(key));
                if (entry != null) {
                    merged.putIfAbsent(key, entry);
                }
            }
        }

        /** {@code size|mtime|mime|etag}, or {@code null} for a corrupted entry (ignored). */
        private static IndexedEntry parseEntry(String value) {
            String[] parts = value.split("\\|", 4);
            if (parts.length != 4) return null;
            try {
                return new IndexedEntry(Long.parseLong(parts[0]), Long.parseLong(parts[1]), parts[2], parts[3]);
            } catch (NumberFormatException _) {
                return null;
            }
        }
    }

    // -- Builder --

    public static final class Builder {
        private final List<ResourceSource> sources = new ArrayList<>();
        private List<String> indexFiles = List.of("index.html");
        private String cacheControl;
        private boolean cacheInMemory;
        private String notFoundFile;
        private String spaFallback;
        private boolean preferPrecompressed;
        private boolean cleanUrls;
        private int sidecarTagLimit = MAX_SIDECAR_TAGS;

        private Builder() {}

        /** The most sidecar tags the handler keeps, {@link #MAX_SIDECAR_TAGS} by default: for the tests. */
        Builder sidecarTagLimit(int limit) {
            this.sidecarTagLimit = limit;
            return this;
        }

        /** Adds a filesystem directory as a source (zero-copy via sendfile). */
        public Builder addPath(Path root) {
            sources.add(new PathSource(root.toAbsolutePath().normalize()));
            return this;
        }

        /** Adds a classpath path as a source (jar, module, META-INF/resources). */
        public Builder addClasspath(String basePath) {
            return addClasspath(Thread.currentThread().getContextClassLoader(), basePath);
        }

        /** Adds a classpath path with a specific ClassLoader. */
        public Builder addClasspath(ClassLoader loader, String basePath) {
            // Normalize: no leading/trailing /
            String normalized = basePath;
            if (normalized.startsWith("/")) normalized = normalized.substring(1);
            if (normalized.endsWith("/")) normalized = normalized.substring(0, normalized.length() - 1);
            sources.add(new ClasspathSource(loader, normalized));
            return this;
        }

        /** Index file for directories (default: "index.html"). */
        public Builder indexFile(String indexFile) {
            return indexFiles(List.of(indexFile));
        }

        /** Index files for directories, in order: a directory serves the first of them it holds. */
        public Builder indexFiles(List<String> indexFiles) {
            this.indexFiles = List.copyOf(indexFiles);
            return this;
        }

        /** Cache-Control header added to every response (e.g. "max-age=3600, public"). */
        public Builder cacheControl(String cacheControl) {
            this.cacheControl = cacheControl;
            return this;
        }

        /**
         * Enables an in-memory cache of the files of 64 KiB or less: their bytes and an {@code ETag}. A file is cached
         * once, whatever alias of its path a request uses ({@code /a.js}, {@code /./a.js}, {@code //a.js}). The cache
         * holds at most 1024 files and 16 MiB; past either, a file is served from its source, uncached. An entry is
         * never refreshed: a file changed on disk is served as it was cached.
         */
        public Builder cacheInMemory(boolean enabled) {
            this.cacheInMemory = enabled;
            return this;
        }

        /**
         * File served with status 404 when the requested resource does not exist.
         * Mutually exclusive with {@link #spaFallback(String)}.
         */
        public Builder notFoundFile(String path) {
            this.notFoundFile = path;
            return this;
        }

        /**
         * File served with status 200 when the requested resource does not exist
         * (typically {@code /index.html} for client-side-routed SPAs).
         * Mutually exclusive with {@link #notFoundFile(String)}.
         */
        public Builder spaFallback(String path) {
            this.spaFallback = path;
            return this;
        }

        /**
         * Enables clean ("pretty") URLs: an extensionless request that matches no file or directory
         * index is retried with a {@code .html} suffix — {@code /admin} and {@code /admin/} both serve
         * {@code admin.html}. Lets a multi-page build expose suffix-free URLs without a per-app redirect
         * (GitHub Pages / Netlify behaviour). Paths whose last segment already has an extension
         * (e.g. {@code /style.css}) are never rewritten. Default: {@code false}.
         */
        public Builder cleanUrls(boolean enabled) {
            this.cleanUrls = enabled;
            return this;
        }

        /**
         * Serves pre-compressed sidecars ({@code path.br}, {@code path.gz}) in preference
         * over the original when the client accepts them. No runtime generation —
         * sidecars must exist on the filesystem (typically produced by
         * {@code chappe-static-index-maven-plugin}).
         */
        public Builder preferPrecompressed(boolean enabled) {
            this.preferPrecompressed = enabled;
            return this;
        }

        /** Builds the handler. At least one source must be configured. */
        public Handler build() {
            if (sources.isEmpty()) {
                throw new IllegalStateException("At least one source (addPath or addClasspath) is required");
            }
            if (notFoundFile != null && spaFallback != null) {
                throw new IllegalStateException("notFoundFile and spaFallback are mutually exclusive");
            }
            return new StaticFileHandler(this);
        }
    }
}

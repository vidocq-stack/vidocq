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
package io.vidocq.jakartaee.champollion.jsonb.spi;

import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;
import jakarta.json.stream.JsonLocation;
import jakarta.json.stream.JsonParser;

import java.math.BigDecimal;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.stream.Stream;

/**
 * The parser a user's {@code JsonbDeserializer} is given: it stands for one value of the document. It has nothing more
 * once that value is read, and {@link #finish()} skips what the deserializer left unread of it, so that the reading of
 * the document goes on from the next member or element whatever the deserializer did.
 *
 * <p>A deserializer called for a part of the value of another one reads the document directly and shares its count of
 * open structures: the parsers of nested deserializers do not pile up.</p>
 *
 * <p>Public because it is referenced by generated Java code in third-party packages. The runtime uses it too.</p>
 */
public final class DeserializerParser implements JsonParser {

    /** The parser of the document and how many structures are open, for a deserializer and the ones it calls. */
    private static final class Document {
        final JsonParser parser;
        int depth;

        Document(JsonParser parser) {
            this.parser = parser;
        }
    }

    private final Document document;
    private final JsonParser parser;
    /** The structures open around the value. */
    private final int enclosing;
    /** The first event of the value when it is read from the document and still to be given by {@link #next()}. */
    private Event first;
    /** Whether the first event of the value is read from the document. */
    private boolean started;

    private DeserializerParser(Document document, Event read, Event first) {
        this.document = document;
        this.parser = document.parser;
        this.enclosing = document.depth - (opens(read) ? 1 : 0);
        this.started = read != null;
        this.first = first;
    }

    /** The parser of the value {@code parser} is just before. */
    public static DeserializerParser before(JsonParser parser) {
        if (parser instanceof PrimedJsonParser primed) {
            if (primed.isSpent()) return before(primed.delegate());
            Event first = primed.next();
            return new DeserializerParser(documentOf(primed.delegate(), first), first, first);
        }
        if (parser instanceof DeserializerParser outer) {
            if (outer.first != null) {
                Event first = outer.next();
                return new DeserializerParser(outer.document, first, first);
            }
            outer.checkNotFinished();
            // The whole value of the outer parser, when it is not started: it will be read once this one is finished.
            outer.started = true;
        }
        return new DeserializerParser(documentOf(parser, null), null, null);
    }

    /** The parser of the value whose first event {@code parser} has just given: {@code first}. */
    public static DeserializerParser on(Event first, JsonParser parser) {
        return new DeserializerParser(documentOf(parser, first), first, null);
    }

    /** The document {@code parser} reads, {@code read} being the last event taken from it, if it opens the value. */
    private static Document documentOf(JsonParser parser, Event read) {
        JsonParser target = parser;
        while (target instanceof PrimedJsonParser primed) target = primed.delegate();
        if (target instanceof DeserializerParser outer) return outer.document;
        var document = new Document(target);
        if (opens(read)) document.depth = 1;
        return document;
    }

    /** Skips what is left of the value, all of it when nothing was read: to call once the deserializer has returned. */
    public void finish() {
        start();
        while (document.depth > enclosing) advance();
    }

    @Override public boolean hasNext() {
        return first != null || !started || document.depth > enclosing;
    }

    @Override public Event next() {
        if (first != null) {
            Event event = first;
            first = null;
            return event;
        }
        checkNotFinished();
        started = true;
        return advance();
    }

    private Event advance() {
        Event event = parser.next();
        if (opens(event)) document.depth++;
        else if (event == Event.END_OBJECT || event == Event.END_ARRAY) document.depth--;
        return event;
    }

    private void checkNotFinished() {
        if (!hasNext()) throw new NoSuchElementException("The JSON value of the deserializer is read to its end");
    }

    private static boolean opens(Event event) {
        return event == Event.START_OBJECT || event == Event.START_ARRAY;
    }

    /** Moves to the first event of the value, for a call that reads the value without asking for an event first. */
    private void start() {
        if (!started) next();
        first = null;
    }

    /** {@code null} until the first event is given, as for a parser that has not started. */
    @Override public Event currentEvent() {
        return started && first == null ? parser.currentEvent() : null;
    }

    @Override public JsonObject getObject() {
        start();
        JsonObject object = parser.getObject();
        document.depth--;
        return object;
    }

    @Override public JsonArray getArray() {
        start();
        JsonArray array = parser.getArray();
        document.depth--;
        return array;
    }

    @Override public JsonValue getValue() {
        start();
        boolean structure = opens(parser.currentEvent());
        JsonValue value = parser.getValue();
        if (structure) document.depth--;
        return value;
    }

    /** The stream reads the document: it has to be read to its end. */
    @Override public Stream<JsonValue> getArrayStream() {
        start();
        Stream<JsonValue> elements = parser.getArrayStream();
        document.depth--;
        return elements;
    }

    /** The stream reads the document: it has to be read to its end. */
    @Override public Stream<Map.Entry<String, JsonValue>> getObjectStream() {
        start();
        Stream<Map.Entry<String, JsonValue>> members = parser.getObjectStream();
        document.depth--;
        return members;
    }

    /** For the value of a whole document only, as the parser of the document allows it nowhere else. */
    @Override public Stream<JsonValue> getValueStream() {
        Stream<JsonValue> values = parser.getValueStream();
        started = true;
        return values;
    }

    @Override public void skipObject() {
        start();
        skip(Event.END_OBJECT, parser::skipObject);
    }

    @Override public void skipArray() {
        start();
        skip(Event.END_ARRAY, parser::skipArray);
    }

    /** A skip closes the innermost structure when it moves the parser to its end; it never leaves the value. */
    private void skip(Event end, Runnable skip) {
        if (!hasNext()) return;
        Event before = parser.currentEvent();
        long offset = parser.getLocation().getStreamOffset();
        skip.run();
        // From the end of an inner structure to the end of the one around it, the event is the same, not the place.
        boolean moved = before != end || parser.getLocation().getStreamOffset() != offset;
        if (moved && parser.currentEvent() == end) document.depth--;
    }

    @Override public String getString() {
        start();
        return parser.getString();
    }

    @Override public boolean isIntegralNumber() {
        start();
        return parser.isIntegralNumber();
    }

    @Override public int getInt() {
        start();
        return parser.getInt();
    }

    @Override public long getLong() {
        start();
        return parser.getLong();
    }

    @Override public BigDecimal getBigDecimal() {
        start();
        return parser.getBigDecimal();
    }

    @Override public JsonLocation getLocation() {
        return parser.getLocation();
    }

    /** Does nothing: the document is read on after the deserializer. */
    @Override public void close() {
        // the parser of the document is closed by the read that opened it
    }
}

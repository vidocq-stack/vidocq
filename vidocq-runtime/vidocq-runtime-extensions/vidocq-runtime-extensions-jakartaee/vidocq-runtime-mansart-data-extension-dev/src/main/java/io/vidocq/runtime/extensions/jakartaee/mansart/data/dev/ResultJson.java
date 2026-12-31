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
package io.vidocq.runtime.extensions.jakartaee.mansart.data.dev;

import io.vidocq.jakartaee.mansart.data.dialect.EntityModel;
import io.vidocq.runtime.spi.devconsole.PanelAction.ActionResult;
import io.vidocq.runtime.spi.devconsole.PanelAction.ActionResult.Column;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * What a repository method returned, as the JSON body of its result and the first words of its summary (spec §6): an
 * entity as an object, a {@code List}, {@code Collection}, {@code Stream} or array as an array of at most
 * {@value #MAX_ROWS} elements (a {@code Stream} read to the next one only, then closed), an {@code Optional} as its
 * value or {@code null}, {@code void} as nothing.
 */
final class ResultJson {

    /** The most elements an array holds. */
    static final int MAX_ROWS = 100;

    /** How deep nested collections are followed; past it an element is its text. */
    private static final int MAX_DEPTH = 8;

    private static final String NO_ROW = "no row";
    private static final String ONE_ROW = "1 row";
    /** The summary of a list cut at {@value #MAX_ROWS} rows. */
    private static final String ROWS = " rows";
    private static final String FIRST_ROWS = "first " + MAX_ROWS + ROWS;

    /**
     * @param body the JSON text, {@code null} for {@code void}
     * @param what {@code 3 rows}, {@code first 100 rows}, {@code 1 row}, {@code no row}, the value such as
     *             {@code 42}, or {@code done}
     * @param rows whether it was a list of rows, whose summary says how long it took
     */
    record Result(String body, String what, boolean rows) {}

    private ResultJson() {}

    /**
     * @param value    what the method returned
     * @param isVoid   whether it returns {@code void}
     * @param entities how entities are written
     */
    static Result of(Object value, boolean isVoid, EntityJson entities) {
        if (isVoid) {
            return new Result(null, "done", false);
        }
        if (value == null) {
            return new Result("null", NO_ROW, false);
        }
        if (value instanceof Optional<?> optional) {
            return optional.isPresent()
                    ? new Result(Json.write(node(optional.get(), entities, 0)), ONE_ROW, false)
                    : new Result("null", NO_ROW, false);
        }
        if (value instanceof Stream<?> stream) {
            try (stream) {
                return rows(firstRows(stream.iterator()), entities);
            }
        }
        if (value instanceof Collection<?> collection) {
            return rows(firstRows(collection.iterator()), entities);
        }
        if (value.getClass().isArray()) {
            List<Object> read = new ArrayList<>();
            int length = Array.getLength(value);
            for (int i = 0; i < length && i <= MAX_ROWS; i++) {
                read.add(Array.get(value, i));
            }
            return rows(read, entities);
        }
        Object node = node(value, entities, 0);
        return new Result(Json.write(node), entities.isEntity(value.getClass()) ? ONE_ROW : String.valueOf(node),
                false);
    }

    /** Up to {@value #MAX_ROWS} + 1 rows of {@code iterator}, the next one left unread. */
    private static List<Object> firstRows(Iterator<?> iterator) {
        List<Object> read = new ArrayList<>();
        while (read.size() <= MAX_ROWS && iterator.hasNext()) {
            read.add(iterator.next());
        }
        return read;
    }

    /** {@code read} holds up to {@value #MAX_ROWS} + 1 rows: the last one only says there were more. */
    private static Result rows(List<Object> read, EntityJson entities) {
        boolean more = read.size() > MAX_ROWS;
        List<Object> kept = more ? read.subList(0, MAX_ROWS) : read;
        List<Object> json = new ArrayList<>(kept.size());
        for (Object row : kept) {
            json.add(node(row, entities, 1));
        }
        return new Result(Json.write(json), more ? FIRST_ROWS : count(kept.size()), true);
    }

    /** {@code no row}, {@code 1 row} or {@code N rows}. */
    static String count(long n) {
        if (n == 0) {
            return NO_ROW;
        }
        return n == 1 ? ONE_ROW : n + ROWS;
    }

    /**
     * The rows of a projection (JDQL console spec §3): an array of at most {@value #MAX_ROWS} objects, one member per
     * column in the columns' order, each value written as an element of a list is; a column named twice keeps its
     * last value.
     */
    static Result table(List<String> columns, List<Object[]> rows, EntityJson entities) {
        boolean more = rows.size() > MAX_ROWS;
        List<Object> json = new ArrayList<>();
        for (Object[] row : more ? rows.subList(0, MAX_ROWS) : rows) {
            Map<String, Object> object = new LinkedHashMap<>();
            for (int i = 0; i < columns.size(); i++) {
                object.put(columns.get(i), node(i < row.length ? row[i] : null, entities, 1));
            }
            json.add(object);
        }
        return new Result(Json.write(json), more ? FIRST_ROWS : count(json.size()), true);
    }

    /**
     * Entities a JDQL query found as a table of rows (SQL spec §4.4): one column per name its objects have, in model
     * order, typed from the attributes ({@link EntityJson#types}); at most {@value #MAX_ROWS} rows, the next one
     * setting {@code more}.
     *
     * @param model the model of the entity the query names
     */
    static Result rows(List<?> found, EntityModel<?> model, EntityJson entities) {
        boolean more = found.size() > MAX_ROWS;
        Map<String, String> types = entities.types(model.entityClass());
        List<List<Object>> rows = new ArrayList<>();
        for (Object entity : more ? found.subList(0, MAX_ROWS) : found) {
            Map<String, Object> json = entities.toJson(entity);
            rows.add(types.keySet().stream().map(json::get).toList());
        }
        List<Column> columns = types.entrySet().stream().map(type -> new Column(type.getKey(), type.getValue()))
                .toList();
        return held(columns, rows, more);
    }

    /**
     * The rows of a JDQL projection as a table of rows (SQL spec §4.4): its columns in order, each typed as the
     * attribute of that name of {@code model}, or {@code object} when it holds entities; an entity, a list, written as
     * its JSON text; at most {@value #MAX_ROWS} rows, the next one setting {@code more}.
     */
    static Result rows(List<String> columns, List<Object[]> rows, EntityModel<?> model, EntityJson entities) {
        boolean more = rows.size() > MAX_ROWS;
        List<Object[]> kept = more ? rows.subList(0, MAX_ROWS) : rows;
        List<Column> shown = shownColumns(columns, kept, entities.types(model.entityClass()), entities);
        List<List<Object>> out = new ArrayList<>();
        for (Object[] row : kept) {
            out.add(cells(row, columns.size(), entities));
        }
        return held(shown, out, more);
    }

    /**
     * A table of rows and its summary words: the body drops the rows that would pass its limit, so the words count the
     * rows it holds, {@code first N rows} when it was cut, never the rows given.
     */
    private static Result held(List<Column> columns, List<List<Object>> rows, boolean more) {
        int held = ActionResult.rowsHeld(columns, rows);
        boolean cut = more || held < rows.size();
        return new Result(ActionResult.rows(null, columns, rows.subList(0, held), cut).body(),
                cut ? "first " + held + ROWS : count(held), true);
    }

    /** The columns, each typed from {@code types} by its name, or {@code object} when it holds entities. */
    private static List<Column> shownColumns(List<String> columns, List<Object[]> kept, Map<String, String> types,
                                             EntityJson entities) {
        List<Column> shown = new ArrayList<>();
        for (int i = 0; i < columns.size(); i++) {
            int at = i;
            boolean holdsEntities = kept.stream().map(row -> at < row.length ? row[at] : null)
                    .anyMatch(value -> value != null && entities.isEntity(value.getClass()));
            shown.add(new Column(columns.get(i), holdsEntities ? "object" : types.getOrDefault(columns.get(i), "")));
        }
        return shown;
    }

    /** The first {@code width} values of {@code row}, a missing one {@code null}, an entity or a list as JSON text. */
    private static List<Object> cells(Object[] row, int width, EntityJson entities) {
        List<Object> values = new ArrayList<>(width);
        for (int i = 0; i < width; i++) {
            Object node = node(i < row.length ? row[i] : null, entities, 1);
            values.add(node instanceof Map<?, ?> || node instanceof List<?> ? Json.write(node) : node);
        }
        return values;
    }

    /** {@code value} as JSON, as an element of a list is written: an entity as an object, a scalar as itself. */
    static Object node(Object value, EntityJson entities) {
        return node(value, entities, 1);
    }

    private static Object node(Object value, EntityJson entities, int depth) {
        if (value == null) {
            return null;
        }
        if (entities.isEntity(value.getClass())) {
            return entities.toJson(value);
        }
        if (depth >= MAX_DEPTH) {
            return Scalars.toJson(value);
        }
        if (value instanceof Optional<?> optional) {
            return optional.isPresent() ? node(optional.get(), entities, depth + 1) : null;
        }
        if (value instanceof Collection<?> collection) {
            List<Object> out = new ArrayList<>();
            Iterator<?> elements = collection.iterator();
            while (out.size() < MAX_ROWS && elements.hasNext()) {
                out.add(node(elements.next(), entities, depth + 1));
            }
            return out;
        }
        if (value.getClass().isArray()) {
            List<Object> out = new ArrayList<>();
            int length = Math.min(Array.getLength(value), MAX_ROWS);
            for (int i = 0; i < length; i++) {
                out.add(node(Array.get(value, i), entities, depth + 1));
            }
            return out;
        }
        return Scalars.toJson(value);
    }
}

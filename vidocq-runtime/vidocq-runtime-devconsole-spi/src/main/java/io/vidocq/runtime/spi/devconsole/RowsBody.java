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
package io.vidocq.runtime.spi.devconsole;

import io.vidocq.runtime.spi.devconsole.PanelAction.ActionResult;
import io.vidocq.runtime.spi.devconsole.PanelAction.ActionResult.Column;
import io.vidocq.runtime.spi.devconsole.PanelAction.ActionResult.MenuItem;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * The body of an {@link ActionResult#TABLE} result, written by hand: this module depends on no JSON library. It stays
 * within {@link ActionResult#MAX_CONTENT} characters: the rows that would pass it are left out and {@code more} set,
 * so that the body is never truncated in the middle of its JSON.
 */
final class RowsBody {

    /** A number as JSON writes it: anything else a {@link Number} prints, such as {@code NaN}, is written as text. */
    private static final Pattern NUMBER = Pattern.compile("-?(0|[1-9]\\d*)(\\.\\d+)?([eE][+-]?\\d+)?");
    /** The end of a body whose rows are not all there, the longer of the two ends. */
    private static final String MORE = "],\"more\":true}";
    /** The end of a body that holds every row. */
    private static final String ALL = "],\"more\":false}";

    private RowsBody() {}

    static String write(List<Column> columns, List<? extends List<?>> rows, boolean more, List<MenuItem> menu) {
        return build(columns, rows, more, menu).body();
    }

    /** How many leading rows {@link #write} keeps: all of them unless the body would pass the limit. */
    static int held(List<Column> columns, List<? extends List<?>> rows, List<MenuItem> menu) {
        return build(columns, rows, false, menu).kept();
    }

    /** A body and how many of the rows given it holds. */
    private record Built(String body, int kept) {}

    private static Built build(List<Column> columns, List<? extends List<?>> rows, boolean more,
                               List<MenuItem> menu) {
        Objects.requireNonNull(columns, "columns");
        Objects.requireNonNull(rows, "rows");
        Objects.requireNonNull(menu, "menu");
        if (menu.size() > ActionResult.MAX_MENU) {
            throw new IllegalArgumentException("a rows result offers at most " + ActionResult.MAX_MENU
                    + " menu entries");
        }
        int width = columns.size();
        for (int r = 0; r < rows.size(); r++) {
            int values = Objects.requireNonNull(rows.get(r), "row").size();
            if (values != width) {
                throw new IllegalArgumentException("row " + r + " has " + values + " values for " + width
                        + " columns");
            }
        }
        StringBuilder out = columns(columns);
        menu(menu, out);
        out.append(",\"rows\":[");
        if (out.length() + MORE.length() > ActionResult.MAX_CONTENT) {
            throw new IllegalArgumentException("the columns and menu of a result pass " + ActionResult.MAX_CONTENT
                    + " characters");
        }
        boolean cut = false;
        int kept = 0;
        StringBuilder row = new StringBuilder();
        for (int r = 0; r < rows.size() && !cut; r++) {
            row.setLength(0);
            row.append(r == 0 ? "[" : ",[");
            writeRow(rows.get(r), row);
            cut = out.length() + row.length() + MORE.length() > ActionResult.MAX_CONTENT;
            if (!cut) {
                out.append(row);
                kept++;
            }
        }
        return new Built(out.append(cut || more ? MORE : ALL).toString(), kept);
    }

    /** The body up to its columns, each with its name and type. */
    private static StringBuilder columns(List<Column> columns) {
        StringBuilder out = new StringBuilder("{\"columns\":[");
        for (int i = 0; i < columns.size(); i++) {
            Column column = Objects.requireNonNull(columns.get(i), "column");
            out.append(i == 0 ? "{\"name\":" : ",{\"name\":");
            JsonText.quote(column.name(), out);
            out.append(",\"type\":");
            JsonText.quote(column.type(), out);
            out.append('}');
        }
        return out.append(']');
    }

    /**
     * Appends the menu, when it has an entry: each entry's arguments as given, a JSON object its record checked, so
     * that a body without a menu is the same as before menus.
     */
    private static void menu(List<MenuItem> menu, StringBuilder out) {
        if (menu.isEmpty()) {
            return;
        }
        out.append(",\"menu\":[");
        for (int i = 0; i < menu.size(); i++) {
            MenuItem item = Objects.requireNonNull(menu.get(i), "menu item");
            out.append(i == 0 ? "{\"label\":" : ",{\"label\":");
            JsonText.quote(item.label(), out);
            out.append(",\"action\":");
            JsonText.quote(item.action(), out);
            out.append(",\"arguments\":").append(item.arguments()).append('}');
        }
        out.append(']');
    }

    /** Appends the values of one row, as a JSON array, to {@code row}. */
    private static void writeRow(List<?> values, StringBuilder row) {
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                row.append(',');
            }
            value(values.get(i), row);
        }
        row.append(']');
    }

    private static void value(Object value, StringBuilder out) {
        switch (value) {
            case null -> out.append("null");
            case Boolean flag -> out.append(flag);
            case Number number when NUMBER.matcher(number.toString()).matches() -> out.append(number);
            default -> JsonText.quote(String.valueOf(value), out);
        }
    }
}

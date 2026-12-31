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
package io.vidocq.jakartaee.mansart.data.core;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;

import com.code_intelligence.jazzer.junit.DictionaryEntries;
import com.code_intelligence.jazzer.junit.FuzzTest;

/**
 * A JDQL statement: it parses into a statement that only names attributes of the entity, or is refused with a
 * {@link JdqlAst.ParseException}.
 */
class JdqlFuzzTest {

    private static final Set<String> ATTRIBUTES =
            Set.of("name", "price", "year", "active", "author", "length", "upper");

    @DictionaryEntries({
        "SELECT ", " FROM ", " WHERE ", " ORDER BY ", " UPDATE ", "DELETE ", " SET ", " AND ", " OR ", " NOT ",
        " IS ", " NULL", " BETWEEN ", " LIKE ", " IN ", " ASC", " DESC", "COUNT(", "this", "SUM(", "AVG(", "MIN(",
        "MAX(", "UPPER(", "LOWER(", "LENGTH(", "ABS(", "CONCAT(", "Book", "name", "price", "year", "active",
        "author", "length", "upper", "true", "false", "<>", "!=", "<=", ">=", "?1", ":p", "''", "9999999999",
        "99999999999999999999", "1.5", "L"
    })
    @FuzzTest
    void parse(byte[] input) {
        JdqlAst.Stmt statement;
        try {
            statement = JdqlAst.parse(new String(input, UTF_8), ATTRIBUTES, "Book");
        } catch (JdqlAst.ParseException _) {
            return;
        }
        check(statement);
    }

    private static void check(JdqlAst.Stmt statement) {
        assertNotNull(statement.kind());
        switch (statement.kind()) {
            case UPDATE -> assertFalse(statement.setAssignments().isEmpty());
            case AGGREGATE -> {
                assertNotNull(statement.aggregateOp());
                attribute(statement.scalarAttr());
            }
            case PROJECT -> attribute(statement.scalarAttr());
            case PROJECT_MULTI -> {
                assertTrue(statement.projectAttrs().size() > 1);
                statement.projectAttrs().forEach(JdqlFuzzTest::attribute);
            }
            default -> {
                // SELECT, COUNT and DELETE carry nothing of their own
            }
        }
        statement.setAssignments().forEach(assignment -> {
            attribute(assignment.attr());
            expression(assignment.value());
        });
        statement.orderBy().forEach(order -> attribute(order.attr()));
        if (statement.where() != null) {
            predicate(statement.where());
        }
    }

    /** A path of the entity: its head is an attribute, and no segment is empty. */
    private static void attribute(String path) {
        String[] segments = path.split("\\.", -1);
        assertTrue(ATTRIBUTES.contains(segments[0]), path);
        for (String segment : segments) {
            assertFalse(segment.isEmpty(), path);
        }
    }

    private static void expression(JdqlAst.Expr expression) {
        switch (expression) {
            case JdqlAst.ExprArg(var argument) -> argument(argument);
            case JdqlAst.ExprAttr(var path) -> attribute(path);
            case JdqlAst.ExprBin(var left, _, var right) -> {
                expression(left);
                expression(right);
            }
            case JdqlAst.ExprFunc(_, var arguments) -> arguments.forEach(JdqlFuzzTest::expression);
        }
    }

    private static void predicate(JdqlAst.Pred predicate) {
        switch (predicate) {
            case JdqlAst.Cmp(var path, _, var value) -> comparison(path, List.of(value));
            case JdqlAst.FnCmp(_, var path, _, var value) -> comparison(path, List.of(value));
            case JdqlAst.Between(var path, var low, var high) -> comparison(path, List.of(low, high));
            case JdqlAst.FnBetween(_, var path, var low, var high) -> comparison(path, List.of(low, high));
            case JdqlAst.In(var path, var values, _) -> comparison(path, values);
            case JdqlAst.FnIn(_, var path, var values, _) -> comparison(path, values);
            case JdqlAst.IsNull(var path, _) -> attribute(path);
            case JdqlAst.FnIsNull(_, var path, _) -> attribute(path);
            case JdqlAst.And(var children) -> children.forEach(JdqlFuzzTest::predicate);
            case JdqlAst.Or(var children) -> children.forEach(JdqlFuzzTest::predicate);
            case JdqlAst.Not(var child) -> predicate(child);
        }
    }

    private static void comparison(String path, List<JdqlAst.ArgRef> arguments) {
        attribute(path);
        assertFalse(arguments.isEmpty());
        arguments.forEach(JdqlFuzzTest::argument);
    }

    private static void argument(JdqlAst.ArgRef argument) {
        if (argument.isLiteral()) {
            assertNotNull(argument.literal());
            if (argument.literal() instanceof Double number) {
                assertTrue(Double.isFinite(number), "a literal that is not a finite number");
            }
        } else if (!argument.isNamed()) {
            assertTrue(argument.positional() >= 1, "a positional parameter counts from 1");
        }
    }
}

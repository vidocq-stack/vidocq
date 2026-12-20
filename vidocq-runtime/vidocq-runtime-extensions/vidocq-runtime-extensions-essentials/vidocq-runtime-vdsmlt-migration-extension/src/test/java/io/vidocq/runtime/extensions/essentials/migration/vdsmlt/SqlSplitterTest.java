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
package io.vidocq.runtime.extensions.essentials.migration.vdsmlt;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A script is split at the semicolons that are not inside a string, an identifier, a comment or a dollar quote. */
class SqlSplitterTest {

    @Test
    void statementsAreSplitAtSemicolonsAndReturnedTrimmed() {
        assertEquals(List.of("CREATE TABLE a (id INT)", "INSERT INTO a VALUES (1)"),
                SqlSplitter.split("  CREATE TABLE a (id INT);\n\n  INSERT INTO a VALUES (1) ;\n"));
    }

    @Test
    void aTrailingStatementWithoutASemicolonCounts() {
        assertEquals(List.of("SELECT 1", "SELECT 2"), SqlSplitter.split("SELECT 1; SELECT 2"));
    }

    @Test
    void aSemicolonInASingleQuotedStringDoesNotSplit() {
        assertEquals(List.of("INSERT INTO t VALUES ('a;b')", "SELECT 2"),
                SqlSplitter.split("INSERT INTO t VALUES ('a;b'); SELECT 2;"));
    }

    @Test
    void aDoubledQuoteIsAnEscapedQuoteNotTheEndOfTheString() {
        assertEquals(List.of("INSERT INTO t VALUES ('it''s;')", "SELECT 2"),
                SqlSplitter.split("INSERT INTO t VALUES ('it''s;'); SELECT 2;"));
    }

    @Test
    void aBackslashEscapesAQuoteInAnEscapeString() {
        assertEquals(List.of("SELECT E'\\';'", "SELECT 2"), SqlSplitter.split("SELECT E'\\';'; SELECT 2;"));
        assertEquals(List.of("SELECT e'a\\\\'", "SELECT 2"), SqlSplitter.split("SELECT e'a\\\\' ; SELECT 2;"),
                "an escaped backslash does not escape the quote");
    }

    @Test
    void aBackslashEscapesNothingInAStandardString() {
        assertEquals(List.of("SELECT 'a\\'", "SELECT 2"), SqlSplitter.split("SELECT 'a\\'; SELECT 2;"));
    }

    @Test
    void aLetterEBeforeAQuoteInsideAWordIsNotAnEscapeString() {
        assertEquals(List.of("SELECT name'a\\'", "SELECT 2"), SqlSplitter.split("SELECT name'a\\'; SELECT 2;"));
    }

    @Test
    void aSemicolonInADoubleQuotedIdentifierDoesNotSplit() {
        assertEquals(List.of("CREATE TABLE \"col;x\" (id INT)", "SELECT 2"),
                SqlSplitter.split("CREATE TABLE \"col;x\" (id INT); SELECT 2;"));
        assertEquals(List.of("SELECT \"a\"\";b\" FROM t", "SELECT 2"),
                SqlSplitter.split("SELECT \"a\"\";b\" FROM t; SELECT 2;"));
    }

    @Test
    void aSemicolonInABacktickIdentifierDoesNotSplit() {
        assertEquals(List.of("CREATE TABLE `col;x` (id INT)", "SELECT 2"),
                SqlSplitter.split("CREATE TABLE `col;x` (id INT); SELECT 2;"));
    }

    @Test
    void aSemicolonInALineCommentDoesNotSplit() {
        assertEquals(List.of("SELECT 1 -- one; two\n, 2", "SELECT 3"),
                SqlSplitter.split("SELECT 1 -- one; two\n, 2; SELECT 3;"));
    }

    @Test
    void aQuoteInALineCommentDoesNotOpenAString() {
        assertEquals(List.of("-- it's here\nSELECT 1", "SELECT 2"),
                SqlSplitter.split("-- it's here\nSELECT 1; SELECT 2;"));
    }

    @Test
    void twoDashesInAStringDoNotStartAComment() {
        assertEquals(List.of("SELECT 'a--b'", "SELECT 2"), SqlSplitter.split("SELECT 'a--b'; SELECT 2;"));
    }

    @Test
    void aSemicolonInABlockCommentDoesNotSplitAndBlockCommentsNest() {
        assertEquals(List.of("SELECT 1 /* a; /* nested; */ b; */ , 2", "SELECT 3"),
                SqlSplitter.split("SELECT 1 /* a; /* nested; */ b; */ , 2; SELECT 3;"));
    }

    @Test
    void aSemicolonInADollarQuotedBodyDoesNotSplit() {
        assertEquals(List.of("DO $$ BEGIN PERFORM 1; PERFORM 2; END $$", "SELECT 2"),
                SqlSplitter.split("DO $$ BEGIN PERFORM 1; PERFORM 2; END $$; SELECT 2;"));
    }

    @Test
    void aTaggedDollarQuoteEndsAtItsOwnTagOnly() {
        assertEquals(List.of("SELECT $fn$ a; $$ b; $fn$", "SELECT 2"),
                SqlSplitter.split("SELECT $fn$ a; $$ b; $fn$; SELECT 2;"));
    }

    @Test
    void aFunctionBodyHoldingSemicolonsIsOneStatement() {
        String function = """
                CREATE FUNCTION add_one(i INT) RETURNS INT AS $body$
                BEGIN
                  RETURN i + 1;
                END;
                $body$ LANGUAGE plpgsql""";

        assertEquals(List.of(function, "SELECT add_one(1)"), SqlSplitter.split(function + ";\nSELECT add_one(1);\n"));
    }

    @Test
    void aPositionalParameterAndADollarInAnIdentifierAreNoDollarQuote() {
        assertEquals(List.of("SELECT $1", "SELECT 2"), SqlSplitter.split("SELECT $1; SELECT 2;"));
        assertEquals(List.of("SELECT a$b$c", "SELECT 2"), SqlSplitter.split("SELECT a$b$c; SELECT 2;"));
    }

    @Test
    void blankAndCommentOnlyStatementsAreDropped() {
        assertEquals(List.of("SELECT 1"), SqlSplitter.split("""
                ;;\s
                ;
                -- nothing here;
                ; /* nor; here */ ;
                SELECT 1;
                -- the end"""));
        assertEquals(List.of(), SqlSplitter.split(""));
        assertEquals(List.of(), SqlSplitter.split("   \n  -- only a comment"));
    }

    @Test
    void commentsInsideAStatementAreKept() {
        assertEquals(List.of("-- the table\nCREATE TABLE a (id INT /* key */)"),
                SqlSplitter.split("-- the table\nCREATE TABLE a (id INT /* key */);"));
    }

    @Test
    void anUnterminatedStringStopsTheScriptNamingTheLineItOpened() {
        var e = assertThrows(IllegalArgumentException.class,
                () -> SqlSplitter.split("SELECT 1;\nSELECT 'abc; SELECT 2;"));

        assertTrue(e.getMessage().contains("string"), e.getMessage());
        assertTrue(e.getMessage().contains("line 2"), e.getMessage());
    }

    @Test
    void anUnterminatedQuotedIdentifierStopsTheScript() {
        var d = assertThrows(IllegalArgumentException.class, () -> SqlSplitter.split("SELECT \"abc;"));
        var b = assertThrows(IllegalArgumentException.class, () -> SqlSplitter.split("\n\nSELECT `abc;"));

        assertTrue(d.getMessage().contains("quoted identifier") && d.getMessage().contains("line 1"), d.getMessage());
        assertTrue(b.getMessage().contains("quoted identifier") && b.getMessage().contains("line 3"), b.getMessage());
    }

    @Test
    void anUnterminatedDollarQuoteStopsTheScript() {
        var e = assertThrows(IllegalArgumentException.class, () -> SqlSplitter.split("DO $body$ BEGIN; END $$;"));

        assertTrue(e.getMessage().contains("dollar-quoted body"), e.getMessage());
        assertTrue(e.getMessage().contains("$body$") && e.getMessage().contains("line 1"), e.getMessage());
    }

    /** A {@code /*} inside a comment opens a nested one, as in PostgreSQL: a path such as {@code src/*.sql} does. */
    @Test
    void anUnterminatedBlockCommentStopsTheScriptAndSaysWhyANestedOneOpened() {
        var e = assertThrows(IllegalArgumentException.class,
                () -> SqlSplitter.split("/* scripts in src/*.sql */\nCREATE TABLE a(id INT);"));

        assertTrue(e.getMessage().contains("block comment"), e.getMessage());
        assertTrue(e.getMessage().contains("line 1"), e.getMessage());
        assertTrue(e.getMessage().contains("nested"), e.getMessage());
    }

    @Test
    void aLineCommentEndsAtACarriageReturnToo() {
        assertEquals(List.of("-- header\rCREATE TABLE a(id INT)", "SELECT 2"),
                SqlSplitter.split("-- header\rCREATE TABLE a(id INT); SELECT 2;"));
    }

    @Test
    void aLineCommentAtTheEndOfTheScriptIsFine() {
        assertEquals(List.of("SELECT 1"), SqlSplitter.split("SELECT 1; -- done"));
    }

    @Test
    void windowsLineEndingsAreKeptInsideAStatement() {
        assertEquals(List.of("SELECT 1,\r\n 2", "SELECT 3"), SqlSplitter.split("SELECT 1,\r\n 2;\r\nSELECT 3;\r\n"));
    }
}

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
package io.vidocq.runtime.tooling;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** The small YAML reader of the migration analysis (Vidocq/vidocq#1402): nested mappings, as properties keys. */
class YamlKeysTest {

    private static List<String> keys(String yaml) {
        return YamlKeys.read(yaml).keys().stream().map(k -> k.line() + " " + k.path()).toList();
    }

    private static List<String> problems(String yaml) {
        return YamlKeys.read(yaml).problems().stream().map(p -> p.line() + " " + p.reason()).toList();
    }

    @Test
    void nestedMappingsBecomeDottedKeysWithTheLineOfTheLeaf() {
        String yaml = """
                server:
                  port: 8080
                  address: 0.0.0.0
                spring:
                  datasource:
                    url: jdbc:h2:mem:test
                    username: sa
                """;
        assertEquals(List.of("2 server.port", "3 server.address", "6 spring.datasource.url",
                "7 spring.datasource.username"), keys(yaml));
        assertEquals(List.of(), problems(yaml));
    }

    @Test
    void aKeyAlreadyWrittenDottedKeepsItsDots() {
        assertEquals(List.of("1 server.port", "3 spring.datasource.url"), keys("""
                server.port: 8080
                spring:
                  datasource.url: x
                """));
    }

    @Test
    void theIndentationMayBeAnyWidthAndMayChange() {
        assertEquals(List.of("3 a.b.c", "4 a.d", "6 e.f"), keys("""
                a:
                    b:
                          c: 1
                    d: 2
                e:
                 f: 3
                """));
    }

    @Test
    void aQuotedKeyAtTheTopIsADottedKeyAndAQuotedNameBelowStaysQuoted() {
        assertEquals(List.of("1 quarkus.http.port", "5 quarkus.datasource.\"my-ds\".jdbc.url",
                "8 quarkus.rest-client.\"a.b\".url"), keys("""
                "quarkus.http.port": 8080
                quarkus:
                  datasource:
                    "my-ds":
                      jdbc.url: x
                  rest-client:
                    'a.b':
                      url: y
                """));
    }

    @Test
    void aQuotedKeyMayHoldAColonAndAHash() {
        assertEquals(List.of("2 a.\"x: y\"", "3 a.\"p # q\""), keys("""
                a:
                  "x: y": 1
                  'p # q': 2
                """));
    }

    @Test
    void commentsAndBlankLinesAreSkipped() {
        assertEquals(List.of("3 a.b", "6 a.c"), keys("""
                # a comment
                a:   # trailing comment
                  b: 1 # another

                  # an indented comment
                  c: "x # not a comment"
                """));
    }

    @Test
    void aDocumentSeparatorStartsANewDocumentAndIsReportedWithItsLine() {
        YamlKeys.Result result = YamlKeys.read("""
                server:
                  port: 1
                ---
                spring:
                  config:
                    activate:
                      on-profile: dev
                server:
                  port: 2
                ...
                ---
                a: 1
                """);
        assertEquals(List.of(3, 11), result.documentLines());
        assertEquals(List.of("2 server.port", "7 spring.config.activate.on-profile", "9 server.port", "12 a"),
                result.keys().stream().map(k -> k.line() + " " + k.path()).toList());
        assertEquals(List.of(), result.problems());
    }

    @Test
    void aLeadingSeparatorIsNotASecondDocument() {
        YamlKeys.Result result = YamlKeys.read("---\na: 1\n");
        assertEquals(List.of(), result.documentLines());
        assertEquals(List.of("2 a"), result.keys().stream().map(k -> k.line() + " " + k.path()).toList());
    }

    @Test
    void aListOfScalarsIsSkippedAndItsKeyIsALeaf() {
        String yaml = """
                a.b:
                  - x
                  - y
                a.c:
                - z
                d: [1, 2]
                """;
        assertEquals(List.of("1 a.b", "4 a.c", "6 d"), keys(yaml));
        assertEquals(List.of(), problems(yaml));
    }

    @Test
    void aMappingInAListItemIsReportedOncePerList() {
        String yaml = """
                a:
                  - name: x
                    value: 1
                  - name: y
                b: 2
                """;
        assertEquals(List.of("2 not read: list of mappings"), problems(yaml));
        assertEquals(List.of("5 b"), keys(yaml));
    }

    @Test
    void aBlockScalarIsSkippedWhateverItHolds() {
        assertEquals(List.of("1 a", "6 b"), keys("a: |\n  x: 1\n  - y\n\n    # c\nb: >-\n  folded: z\n"));
    }

    @Test
    void aValueOnSeveralLinesIsOneLeaf() {
        assertEquals(List.of("1 a", "4 b"), keys("""
                a: first part
                  second part
                  third: part
                b: 1
                """));
        assertEquals(List.of("1 a", "3 c"), keys("a: \"never closed\n  b: 1\nc: 2\n"));
    }

    @Test
    void anAnchorAMergeKeyAnAliasAndAFlowMappingAreReportedNotRead() {
        String yaml = """
                base: &base
                  a: 1
                other:
                  <<: *base
                  b: 2
                ref: *base
                flow: {x: 1, y: 2}
                seq: [{x: 1}]
                ok: 3
                """;
        assertEquals(List.of("1 cannot be read: anchor", "4 cannot be read: merge key",
                "6 cannot be read: alias", "7 cannot be read: flow mapping",
                "8 cannot be read: flow sequence of mappings"), problems(yaml));
        assertEquals(List.of("2 base.a", "5 other.b", "6 ref", "9 ok"), keys(yaml));
    }

    @Test
    void aTabInTheIndentationIsReportedAndTheBlockUnderItIsNotTrusted() {
        String yaml = "a:\n\tb: 1\n\tc: 2\nd: 3\n";
        assertEquals(List.of("2 cannot be read: tab in the indentation"), problems(yaml));
        assertEquals(List.of("4 d"), keys(yaml));
    }

    @Test
    void aTabAfterTheKeyIsPartOfTheValue() {
        assertEquals(List.of("1 a"), keys("a:\t1\n"));
        assertEquals(List.of(), problems("a:\t1\n"));
    }

    @Test
    void aLineThatIsNoMappingEntryIsReported() {
        String yaml = "a: 1\nthis is text\nb: 2\n";
        assertEquals(List.of("2 cannot be read: not a mapping entry"), problems(yaml));
        assertEquals(List.of("1 a", "3 b"), keys(yaml));
    }

    @Test
    void anEmptyFileAndAFileOfComments() {
        assertEquals(List.of(), keys(""));
        assertEquals(List.of(), keys("# nothing\n\n---\n"));
        assertEquals(List.of(), problems(""));
    }

    @Test
    void windowsLineEndingsAndAByteOrderMarkChangeNothing() {
        assertEquals(List.of("2 server.port", "3 server.address"),
                keys("\uFEFFserver:\r\n  port: 1\r\n  address: x\r\n"));
    }

    @Test
    void aVeryLongFileIsReadInLinearTime() {
        StringBuilder yaml = new StringBuilder();
        for (int i = 0; i < 200_000; i++) {
            yaml.append('k').append(i).append(":\n  v: ").append(i).append('\n');
        }
        String text = yaml.toString();
        YamlKeys.Result result = assertTimeoutPreemptively(Duration.ofSeconds(20), () -> YamlKeys.read(text));
        assertEquals(200_000, result.keys().size());
        assertEquals("k199999.v", result.keys().getLast().path());
        assertEquals(400_000, result.keys().getLast().line());
    }

    @Test
    void aKeyWithAnEmptyValueIsALeafUnlessItHasChildren() {
        assertEquals(List.of("1 a", "3 b.c"), keys("a:\nb:\n  c: 1\n"));
    }
}

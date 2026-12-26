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

import java.util.ArrayList;
import java.util.List;

/**
 * The imports and the annotations a Java source uses, read lexically (Vidocq/vidocq#1402): comments, strings,
 * characters and text blocks are skipped, and nothing is resolved but the names an import gives. It is not a Java
 * parser, and it never throws: what it cannot make sense of it leaves out.
 */
final class JavaUses {

    /** An import: {@code name} has no trailing {@code .*}; {@code wildcard} says it had one. */
    record Import(int line, String name, boolean wildcard) {}

    /** An annotation as it is written: a simple name, or a qualified one. */
    record Annotation(int line, String name) {}

    /** What a source uses. */
    record Result(List<Import> imports, List<Annotation> annotations) {

        /**
         * The fully qualified names an annotation written as {@code written} may stand for, most likely first: the
         * single-type import of its name, else one name per wildcard import. A qualified name stands for itself,
         * unless it starts with a type, as {@code Outer.Inner} does.
         */
        List<String> candidates(String written) {
            int dot = written.indexOf('.');
            if (dot < 0) {
                return resolve(written);
            }
            if (!Character.isUpperCase(written.charAt(0))) {
                return List.of(written);
            }
            String rest = written.substring(dot);
            return resolve(written.substring(0, dot)).stream().map(name -> name + rest).toList();
        }

        private List<String> resolve(String simple) {
            List<String> single = new ArrayList<>();
            List<String> wildcard = new ArrayList<>();
            for (Import i : imports) {
                if (i.wildcard()) {
                    wildcard.add(i.name() + '.' + simple);
                } else if (i.name().endsWith('.' + simple)) {
                    single.add(i.name());
                }
            }
            return single.isEmpty() ? List.copyOf(wildcard) : List.copyOf(single);
        }
    }

    private enum Type { IDENTIFIER, DOT, STAR, AT, SEMICOLON, OTHER }

    private record Token(Type type, String text, int line) {}

    private JavaUses() {}

    /** The imports and annotations of a source, with their lines. */
    static Result scan(String source) {
        List<Token> tokens = tokenize(source);
        List<Import> imports = new ArrayList<>();
        List<Annotation> annotations = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.type() == Type.IDENTIFIER && token.text().equals("import")) {
                readImport(tokens, i, imports);
            } else if (token.type() == Type.AT && i + 1 < tokens.size() && tokens.get(i + 1).type() == Type.IDENTIFIER
                    && !tokens.get(i + 1).text().equals("interface")) {
                annotations.add(new Annotation(token.line(), qualifiedName(tokens, i + 1)));
            }
        }
        return new Result(List.copyOf(imports), List.copyOf(annotations));
    }

    private static String qualifiedName(List<Token> tokens, int from) {
        StringBuilder name = new StringBuilder(tokens.get(from).text());
        int i = from + 1;
        while (i + 1 < tokens.size() && tokens.get(i).type() == Type.DOT
                && tokens.get(i + 1).type() == Type.IDENTIFIER) {
            name.append('.').append(tokens.get(i + 1).text());
            i += 2;
        }
        return name.toString();
    }

    private static void readImport(List<Token> tokens, int at, List<Import> imports) {
        int i = at + 1;
        if (i < tokens.size() && tokens.get(i).type() == Type.IDENTIFIER && tokens.get(i).text().equals("static")) {
            i++;
        }
        if (i >= tokens.size() || tokens.get(i).type() != Type.IDENTIFIER) {
            return;
        }
        StringBuilder name = new StringBuilder(tokens.get(i++).text());
        boolean wildcard = false;
        while (i + 1 < tokens.size() && tokens.get(i).type() == Type.DOT) {
            Token next = tokens.get(i + 1);
            if (next.type() == Type.IDENTIFIER) {
                name.append('.').append(next.text());
            } else if (next.type() == Type.STAR) {
                wildcard = true;
            } else {
                return;
            }
            i += 2;
            if (wildcard) {
                break;
            }
        }
        if (i < tokens.size() && tokens.get(i).type() == Type.SEMICOLON) {
            imports.add(new Import(tokens.get(at).line(), name.toString(), wildcard));
        }
    }

    private static List<Token> tokenize(String source) {
        return new Lexer(source).run();
    }

    /** Cuts a source into the tokens the scan needs, leaving out blanks, comments and the inside of literals. */
    private static final class Lexer {
        private final String source;
        private final int length;
        private final List<Token> tokens = new ArrayList<>();
        private int line = 1;
        private int i;

        Lexer(String source) {
            this.source = source;
            this.length = source.length();
        }

        List<Token> run() {
            while (i < length) {
                char c = source.charAt(i);
                if (c == '\n') {
                    line++;
                    i++;
                } else if (Character.isWhitespace(c)) {
                    i++;
                } else if (source.startsWith("//", i)) {
                    lineComment();
                } else if (source.startsWith("/*", i)) {
                    blockComment();
                } else if (source.startsWith("\"\"\"", i)) {
                    textBlock();
                } else if (c == '"' || c == '\'') {
                    literal(c);
                } else if (Character.isJavaIdentifierStart(c)) {
                    identifier();
                } else if (Character.isDigit(c)) {
                    number();
                } else {
                    tokens.add(new Token(punctuation(c), String.valueOf(c), line));
                    i++;
                }
            }
            return tokens;
        }

        private static Type punctuation(char c) {
            return switch (c) {
                case '.' -> Type.DOT;
                case '*' -> Type.STAR;
                case '@' -> Type.AT;
                case ';' -> Type.SEMICOLON;
                default -> Type.OTHER;
            };
        }

        private void lineComment() {
            while (i < length && source.charAt(i) != '\n') {
                i++;
            }
        }

        private void blockComment() {
            int end = source.indexOf("*/", i + 2);
            int stop = end < 0 ? length : end + 2;
            line += newlines(i, stop);
            i = stop;
        }

        /** A text block ends at the next {@code """} that no backslash escapes; a source that ends first ends it. */
        private void textBlock() {
            tokens.add(new Token(Type.OTHER, "", line));
            int stop = i + 3;
            while (stop < length && !source.startsWith("\"\"\"", stop)) {
                stop += source.charAt(stop) == '\\' ? 2 : 1;
            }
            stop = Math.min(stop + 3, length);
            line += newlines(i, stop);
            i = stop;
        }

        /** A string or character literal ends at its closing quote, or at the end of its line when unclosed. */
        private void literal(char quote) {
            tokens.add(new Token(Type.OTHER, "", line));
            i++;
            while (i < length && source.charAt(i) != '\n' && source.charAt(i) != quote) {
                boolean escape = source.charAt(i) == '\\' && i + 1 < length && source.charAt(i + 1) != '\n';
                i += escape ? 2 : 1;
            }
            if (i < length && source.charAt(i) == quote) {
                i++;
            }
        }

        private void identifier() {
            int start = i;
            while (i < length && Character.isJavaIdentifierPart(source.charAt(i))) {
                i++;
            }
            tokens.add(new Token(Type.IDENTIFIER, source.substring(start, i), line));
        }

        private void number() {
            while (i < length && (Character.isJavaIdentifierPart(source.charAt(i)) || source.charAt(i) == '.')) {
                i++;
            }
            tokens.add(new Token(Type.OTHER, "", line));
        }

        private int newlines(int from, int to) {
            int count = 0;
            for (int k = from; k < to; k++) {
                if (source.charAt(k) == '\n') {
                    count++;
                }
            }
            return count;
        }
    }
}

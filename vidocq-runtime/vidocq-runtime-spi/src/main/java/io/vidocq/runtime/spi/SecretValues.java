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
package io.vidocq.runtime.spi;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The secrets of a message or a configured value replaced by {@value #MASK}: one rule, for every extension that shows
 * a message, a log line or a value that may hold a JDBC URL, a connection string, a header or a command line.
 *
 * <p><b>Which key is a secret.</b> A key is a run of letters, digits, {@code _}, {@code .}, {@code -} or {@code %}.
 * It names a secret when, once its {@code %xx} escapes are decoded and ignoring case, it holds one of the
 * {@linkplain #secretWords secret words}: {@code password}, {@code pwd}, {@code secret}, {@code token},
 * {@code apikey}, {@code sslkey}, ... ({@link #isSecretKey}); a caller may pass a rule of its own, which replaces
 * this one and sees the key decoded. A bare {@code pass} or {@code key} is not one: it would match keys such as
 * {@code bypassCache} or {@code keyboard}.
 *
 * <p><b>What is masked.</b>
 * <ul>
 *   <li>the value of a secret {@code key=value}, blanks allowed before the {@code =};</li>
 *   <li>the value of a secret JSON member, {@code "password":"x"}, {@code "token": 123}: a string keeps its
 *       quotes;</li>
 *   <li>what follows an {@code Authorization:} or {@code Proxy-Authorization:} header to the end of its line, but its
 *       scheme ({@code Bearer}, {@code Basic}, {@code Digest}, {@code Token}), and an {@code x-api-key:},
 *       {@code api-key:} or {@code apikey:} header to the end of its line, in any case;</li>
 *   <li>the argument of a long option that names a secret, {@code --db-password xyz}; {@code --password=xyz} is a
 *       {@code key=value}. A short option, {@code -p xyz}, is not read;</li>
 *   <li>the user information of a URL, {@code //user:password@}: all after the {@code //} through its last {@code @},
 *       the {@code //} and the {@code @} kept, so a password may hold a {@code /}, a {@code :} or an {@code @}. It is
 *       looked for up to a blank, a {@code "}, a {@code <} or a {@code >}, a {@code ?} or a {@code #} once a
 *       {@code /} has started a path, or a {@code ,} that starts another URL, as in
 *       {@code http://u:p@a,http://u:q@b}, or, when the authority starts like {@code user:password} and holds no
 *       {@code @} before such a character, the first {@code @} after it on the line, before the next {@code //} and
 *       with no {@code =} in between, ends the user information, so a password may hold a blank, a quote, a bracket, or
 *       a {@code ?} or {@code #} after a {@code /}; with no path, {@code http://h?mail=a@b} shows
 *       {@code http://***@b}. An
 *       {@code @} in a path is so taken for the end
 *       of the user information, {@code x://h/p@q} shows {@code x://***@q}: more hidden than needed, never less. One
 *       that shows nothing but {@code *} and {@code :} is left as it is;</li>
 *   <li>Oracle's {@code user/password@}, {@code jdbc:oracle:thin:scott/tiger@db:1521/ORCL}: in a {@code jdbc:} URL
 *       with no {@code //} authority before its last {@code @}, as {@code JdbcUrls} reads it, all from the colon
 *       before its first {@code /} or {@code @} through that last {@code @}, up to a blank or a {@code ?}, or, when none holds an {@code @} and a {@code user/} precedes it, the
 *       first {@code @} after it on the line, before the next {@code jdbc:} and with no {@code =} in between: the
 *       password may hold a blank or a {@code ?};</li>
 *   <li>the whole line after an OTLP exporter's headers key ({@link #isHeadersKey}) and its {@code =} or
 *       {@code :}, {@code otel.exporter.otlp.headers=Authorization=Bearer x}, and the value of such a JSON member,
 *       whatever the caller's rule for keys.</li>
 * </ul>
 *
 * <p><b>Where a {@code key=value} value ends.</b> A value that starts with {@code '} or {@code "} ends at the matching
 * quote; with none, everything after the key is masked. Otherwise the first {@code ?} or {@code ;} of the text, of the
 * word in a message, sets how entries are separated, as for a JDBC URL: after a {@code ;}, a value ends at the next
 * {@code ;} only; after a {@code ?}, at the next {@code &} only. So {@code ;password=a&b} and {@code ?password=a;b} are
 * masked whole, and so is a {@code ?}, a {@code #} or a {@code ,} in a value. A value in braces, SQL Server's
 * {@code {a;b}}, is one value; an unbalanced brace masks everything after the key. With no {@code ?} or {@code ;}
 * before the key, the value runs to the end of the word in a message, or of the text in a value. In a message
 * ({@link #maskText}) a blank also ends a value and the word, unless a separator of the style
 * follows on the line: the value then runs to it, so {@code ;password=my secret phrase;encrypt=true} is masked whole;
 * in a value ({@link #maskValue}) only a separator does.
 *
 * <p><b>Failing closed.</b> After a masked value, an entry with no {@code =}, or with nothing but blanks before its
 * {@code =}, may be the rest of the value, as {@code b} in {@code ?password=a&b}: it is masked too, and so is every
 * entry between the value and it, as in {@code ?password=a&x=1&b}, up to the next entry that holds a secret
 * {@code key=}, which does the same for its own value. An empty entry, as in {@code ?password=a&&b}, neither ends nor
 * resets that. A password that holds a separator followed by a key and an {@code =}, as {@code ;password=a;b=c}, still
 * shows {@code ;b=c}: a driver reads it as a setting of its own too.
 *
 * <p>The text is read left to right, without a regular expression, and no character is read more than a few times:
 * its time is linear in its length, whatever it holds.
 */
public final class SecretValues {

    /** What replaces a secret value. */
    public static final String MASK = "***";

    /** The secret words that both a key and a long option may hold, and the scheme of a token. */
    private static final String PASSWORD = "password";
    private static final String SECRET = "secret";
    private static final String TOKEN = "token";

    /** What a key holds, ignoring case, when its value is a credential. */
    private static final List<String> SECRET_WORDS = List.of(PASSWORD, "passwd", "pwd", SECRET, TOKEN,
            "credential", "passcode", "passphrase", "apikey", "api_key", "api-key", "access_key", "private_key",
            "privatekey", "sslkey");

    /** The headers whose value is a credential, lower-cased, and the schemes an authorization header shows. */
    private static final Set<String> SECRET_HEADERS =
            Set.of("authorization", "proxy-authorization", "x-api-key", "api-key", "apikey");
    private static final Set<String> SCHEMES = Set.of("bearer", "basic", "digest", TOKEN);

    /** The secret words a long option names when its argument is a credential. */
    private static final List<String> OPTION_WORDS = List.of(PASSWORD, SECRET, TOKEN);
    private static final String LONG_OPTION = "--";

    /** The separator of a text with no {@code ?} or {@code ;} yet: none; also what no character reads as. */
    private static final char NONE = 0;

    /** The scheme of a JDBC URL, whose Oracle form carries {@code user/password@} after a colon. */
    private static final String JDBC = "jdbc";

    /** What an OpenTelemetry exporter key holds, once lower-cased with its {@code _} read as {@code .}. */
    private static final String OTLP_PREFIX = "otel.exporter.otlp.";
    private static final String HEADERS_SUFFIX = ".headers";

    private SecretValues() {
    }

    /**
     * Whether {@code key} names the headers an OTLP exporter sends, which carry its credentials, such as
     * {@code Authorization=Bearer …}: {@code otel.exporter.otlp.headers}, {@code otel.exporter.otlp.<signal>.headers}
     * or their environment spelling, {@code OTEL_EXPORTER_OTLP_HEADERS}, {@code OTEL_EXPORTER_OTLP_TRACES_HEADERS}, in
     * any case, a profile prefix such as {@code %dev.} allowed. Its whole value is a secret.
     *
     * @param key the key, or {@code null}
     * @return {@code false} for {@code null}
     */
    public static boolean isHeadersKey(String key) {
        if (key == null) {
            return false;
        }
        String plain = key.toLowerCase(Locale.ROOT).replace('_', '.');
        return plain.contains(OTLP_PREFIX) && plain.endsWith(HEADERS_SUFFIX);
    }

    /**
     * The words a key holds, ignoring case, when it names a secret: the rule of {@link #isSecretKey}, for an extension
     * that reads keys its own way, as the JDBC URL redaction of the pools does.
     *
     * @return the words, lower-cased
     */
    public static List<String> secretWords() {
        return SECRET_WORDS;
    }

    /**
     * Whether {@code key} names a secret: once its {@code %xx} escapes are decoded and ignoring case, it holds one of
     * the {@linkplain #secretWords secret words}.
     *
     * @param key the key, or {@code null}
     * @return {@code false} for {@code null}
     */
    public static boolean isSecretKey(String key) {
        return key != null && holdsSecretWord(decoded(key));
    }

    /**
     * Whether {@code key}, as it is, without decoding, holds one of the {@linkplain #secretWords secret words},
     * ignoring case: the rule a {@code mask} method applies to a key it has decoded.
     *
     * @param key the key, or {@code null}
     * @return {@code false} for {@code null}
     */
    public static boolean holdsSecretWord(String key) {
        return key != null && holdsAny(key, SECRET_WORDS);
    }

    /**
     * A message, a log line or an exception text, with its secrets masked; a blank ends a value.
     *
     * @param text the text, or {@code null}
     * @return the masked text, {@code null} for {@code null}
     */
    public static String maskText(String text) {
        return maskText(text, SecretValues::holdsSecretWord);
    }

    /**
     * {@link #maskText(String)} with a rule of the caller's for which key names a secret, instead of the default one.
     *
     * @param text      the text, or {@code null}
     * @param secretKey whether a key, its {@code %xx} escapes decoded, names a secret
     * @return the masked text, {@code null} for {@code null}
     */
    public static String maskText(String text, Predicate<String> secretKey) {
        return text == null ? null : new Masker(text, secretKey, true).run();
    }

    /**
     * One configured value, such as a JDBC URL, with its secrets masked; a blank is part of a value.
     *
     * @param value the value, or {@code null}
     * @return the masked value, {@code null} for {@code null}
     */
    public static String maskValue(String value) {
        return maskValue(value, SecretValues::holdsSecretWord);
    }

    /**
     * {@link #maskValue(String)} with a rule of the caller's for which key names a secret, instead of the default one.
     *
     * @param value     the value, or {@code null}
     * @param secretKey whether a key, its {@code %xx} escapes decoded, names a secret
     * @return the masked value, {@code null} for {@code null}
     */
    public static String maskValue(String value, Predicate<String> secretKey) {
        return value == null ? null : new Masker(value, secretKey, false).run();
    }

    /** How many characters one pass reads, for the tests that check it stays linear. */
    static long steps(String text, boolean message) {
        Masker masker = new Masker(text, SecretValues::holdsSecretWord, message);
        masker.run();
        return masker.steps;
    }

    /** {@code text} with its {@code %xx} escapes decoded, each to the one character of its code. */
    static String decoded(String text) {
        if (text.indexOf('%') < 0) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            int high = c == '%' && i + 2 < text.length() ? Character.digit(text.charAt(i + 1), 16) : -1;
            int low = high >= 0 ? Character.digit(text.charAt(i + 2), 16) : -1;
            if (low >= 0) {
                out.append((char) (high * 16 + low));
                i += 3;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static boolean holdsAny(String key, List<String> words) {
        String lower = key.toLowerCase(Locale.ROOT);
        for (String word : words) {
            if (lower.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /** One pass over one text. */
    private static final class Masker {

        private final String text;
        private final int length;
        private final Predicate<String> secretKey;
        private final boolean blankEnds;
        private final StringBuilder out;
        private char style = NONE;
        private long steps;
        /** Where the last authority read for user info ended: a {@code //} before it is not read again. */
        private int userInfoReadTo;
        /** Where the last JDBC URL read for Oracle's user info ended: a {@code jdbc:} before it is not read again. */
        private int oracleReadTo;
        /** Where the last look for a separator after a value with blanks ended: no separator before this point. */
        private int noSeparatorTo = -1;

        Masker(String text, Predicate<String> secretKey, boolean blankEnds) {
            this.text = text;
            this.length = text.length();
            this.secretKey = secretKey;
            this.blankEnds = blankEnds;
            this.out = new StringBuilder(length);
        }

        String run() {
            int i = 0;
            while (i < length) {
                i = isKeyChar(at(i)) ? afterKey(i) : afterOther(i);
            }
            return out.toString();
        }

        /** The character at {@code i}, {@link #NONE} past the end; every read is counted. */
        private char at(int i) {
            steps++;
            return i >= 0 && i < length ? text.charAt(i) : NONE;
        }

        /** Copies a character that starts no key; a blank of a message ends its word, a first ? or ; sets a style. */
        private int afterOther(int i) {
            char c = at(i);
            if (c == '/' && i >= userInfoReadTo && at(i + 1) == '/') {
                int masked = userInfo(i);
                if (masked >= 0) {
                    return masked;
                }
            }
            if (blankEnds && Character.isWhitespace(c)) {
                style = NONE;
            } else if (style == NONE && (c == '?' || c == ';')) {
                style = c == '?' ? '&' : ';';
            }
            out.append(c);
            return i + 1;
        }

        /** Copies the key that starts at {@code start}, or masks what follows it when it introduces a secret. */
        private int afterKey(int start) {
            int keyEnd = keyEnd(start, length);
            int masked = isJdbc(start, keyEnd) ? oracleUser(start, keyEnd) : -1;
            if (masked >= 0) {
                return masked;
            }
            masked = maskedAfter(start, keyEnd);
            if (masked >= 0) {
                return masked;
            }
            out.append(text, start, keyEnd);
            return keyEnd;
        }

        /** Where what the key {@code [start, keyEnd)} introduces ends once masked; {@code -1} when it is no secret. */
        private int maskedAfter(int start, int keyEnd) {
            if (at(start - 1) == '"' && at(keyEnd) == '"') {
                return jsonMember(start, keyEnd);
            }
            int next = skipBlanks(keyEnd);
            char c = at(next);
            if ((c == '=' || c == ':') && isHeadersKey(text.substring(start, keyEnd))) {
                return headersSetting(start, next);
            }
            if (c == '=') {
                return isSecret(start, keyEnd) ? assignment(start, next) : -1;
            }
            if (c == ':') {
                return isHeader(start, keyEnd) ? header(start, next) : -1;
            }
            boolean argument = next > keyEnd && c != NONE && !(blankEnds && isLineEnd(c));
            return argument && isSecretOption(start, keyEnd) ? option(start, next) : -1;
        }

        private int keyEnd(int start, int limit) {
            int i = start;
            while (i < limit && isKeyChar(at(i))) {
                i++;
            }
            return i;
        }

        private int skipBlanks(int from) {
            int i = from;
            while (i < length && isBlank(at(i))) {
                i++;
            }
            return i;
        }

        private boolean isSecret(int start, int keyEnd) {
            return secretKey.test(decoded(text.substring(start, keyEnd)));
        }

        private boolean isHeader(int start, int keyEnd) {
            return SECRET_HEADERS.contains(text.substring(start, keyEnd).toLowerCase(Locale.ROOT));
        }

        private boolean isSecretOption(int start, int keyEnd) {
            return text.startsWith(LONG_OPTION, start) && holdsAny(text.substring(start, keyEnd), OPTION_WORDS);
        }

        /**
         * {@code otel.exporter.otlp.headers=…} or {@code …: …}: the key, its separator and the blanks after it kept,
         * the rest of the line masked.
         */
        private int headersSetting(int start, int separator) {
            out.append(text, start, skipBlanks(separator + 1)).append(MASK);
            return lineEnd(separator + 1);
        }

        /** {@code key=value}: the key and its {@code =} kept, the value and what may be the rest of it masked. */
        private int assignment(int start, int equals) {
            out.append(text, start, equals + 1).append(MASK);
            int from = blankEnds ? skipBlanks(equals + 1) : equals + 1;
            if (isQuote(at(from))) {
                int close = closingQuote(from, false);
                if (close < 0) {
                    return length;
                }
                from = close + 1;
            }
            int end = valueEnd(from);
            return end < 0 ? length : fragmentsAfter(end);
        }

        /**
         * Where the value that starts at {@code from} ends. In a message, a blank ends it, unless a separator of the
         * style of its word follows on the same line: then it is that separator, so the words of a passphrase are
         * masked as {@code ;password=my secret phrase;encrypt=true}.
         */
        private int valueEnd(int from) {
            if (!blankEnds || style == NONE || from < noSeparatorTo) {
                return entryEnd(from, blankEnds);
            }
            int end = entryEnd(from, false);
            if (end >= 0 && end < length && at(end) == style) {
                return end;
            }
            noSeparatorTo = end < 0 ? length : end;
            return entryEnd(from, true);
        }

        /** {@code "key": value}: the key kept, a string value replaced by a masked string, any other by the mask. */
        private int jsonMember(int start, int keyEnd) {
            int colon = skipWhitespace(keyEnd + 1);
            if (at(colon) != ':' || !(isSecret(start, keyEnd) || isHeadersKey(text.substring(start, keyEnd)))) {
                return -1;
            }
            int from = skipWhitespace(colon + 1);
            out.append(text, start, from);
            if (at(from) == '"') {
                out.append('"').append(MASK).append('"');
                int close = closingQuote(from, true);
                return close < 0 ? length : close + 1;
            }
            out.append(MASK);
            int i = from;
            while (i < length && ",}] \t\r\n".indexOf(at(i)) < 0) {
                i++;
            }
            return i;
        }

        /** {@code Authorization: Bearer x}: the header and its scheme kept, the rest of the line masked. */
        private int header(int start, int colon) {
            int from = skipBlanks(colon + 1);
            out.append(text, start, from);
            int word = from;
            while (word < length && !Character.isWhitespace(at(word))) {
                word++;
            }
            if (word < length && isBlank(at(word)) && SCHEMES.contains(
                    text.substring(from, word).toLowerCase(Locale.ROOT))) {
                out.append(text, from, skipBlanks(word));
            }
            out.append(MASK);
            return lineEnd(word);
        }

        /** Where the line that holds {@code from} ends: its line break, or the end of the text. */
        private int lineEnd(int from) {
            int end = from;
            while (end < length && !isLineEnd(at(end))) {
                end++;
            }
            return end;
        }

        /**
         * {@code //user:password@}: when the authority that follows the {@code //} at {@code slashes} holds an
         * {@code @}, the {@code //} kept and all before its last {@code @} masked; {@code -1} when there is none, or
         * when it shows nothing but {@code *} and {@code :} already. The authority, read once, ends at a blank, or at
         * a {@code ?} or a {@code #} once a {@code /} has started a path, so a password may hold a {@code /}.
         */
        private int userInfo(int slashes) {
            int from = slashes + 2;
            int lastAt = -1;
            boolean path = false;
            int end = from;
            while (end < length) {
                char c = at(end);
                if (endsAuthority(c, path, end)) {
                    break;
                }
                path |= c == '/';
                lastAt = c == '@' ? end : lastAt;
                end++;
            }
            userInfoReadTo = end;
            if (lastAt < 0 && holdsUserAndPassword(from, end)) {
                lastAt = atAfterBreak(end);
            }
            if (lastAt < 0 || isMasked(from, lastAt)) {
                return -1;
            }
            out.append("//").append(MASK);
            return lastAt;
        }

        /**
         * The last {@code @} of the user information whose password holds what ended the authority at {@code end}: a
         * blank, a quote, a bracket, or a {@code ?} or a {@code #} after a {@code /}. The first {@code @} after
         * {@code end} on the line, with no {@code =} before it and before the next {@code //}, which starts another
         * URL, then every {@code @} that follows it up to what ends an authority; {@code -1} when there is none. The
         * text read is not read again for a {@code //}.
         */
        private int atAfterBreak(int end) {
            int limit = end;
            while (limit < length && !isLineEnd(at(limit)) && !(at(limit) == '/' && at(limit + 1) == '/')) {
                limit++;
            }
            userInfoReadTo = limit;
            int first = indexOf('@', end, limit);
            if (first < 0 || indexOf('=', end, first) >= 0) {
                return -1;
            }
            int lastAt = first;
            int tail = first + 1;
            while (tail < length && !endsAuthority(at(tail), true, tail)) {
                lastAt = at(tail) == '@' ? tail : lastAt;
                tail++;
            }
            userInfoReadTo = Math.max(limit, tail);
            return lastAt;
        }

        /**
         * Whether the authority that starts at {@code from} and was read up to {@code end} begins like
         * {@code user:password}: a {@code :} before its first {@code /}, with more than digits after the last one,
         * which a host and its port are.
         */
        private boolean holdsUserAndPassword(int from, int end) {
            int colon = -1;
            int i = from;
            while (i < end && at(i) != '/') {
                colon = at(i) == ':' ? i : colon;
                i++;
            }
            for (int j = colon + 1; colon >= 0 && j < i; j++) {
                if (!Character.isDigit(at(j))) {
                    return true;
                }
            }
            return false;
        }

        /**
         * {@code jdbc:oracle:thin:user/password@host}: when the URL whose {@code jdbc} key is {@code [start, keyEnd)}
         * has no {@code //} authority before its last {@code @}, all from the colon before its first {@code /} or
         * {@code @} through that last {@code @} masked, the {@code @} kept; {@code -1} otherwise. The URL, read once,
         * ends at a blank or a {@code ?}, so a password may hold a {@code /}, a {@code //}, a {@code :} or an
         * {@code @}.
         */
        private int oracleUser(int start, int keyEnd) {
            int end = oracleEnd(keyEnd + 1);
            oracleReadTo = end;
            int firstAt = indexOf('@', keyEnd, end);
            if (firstAt < 0) {
                firstAt = atAfterOracleBreak(keyEnd, end);
                if (firstAt < 0) {
                    return -1;
                }
                end = oracleEnd(firstAt + 1);
                oracleReadTo = end;
            }
            int lastAt = lastIndexOf('@', firstAt, end);
            int slash = indexOf('/', keyEnd, lastAt);
            if (slash >= 0 && opensAuthority(keyEnd, slash)) {
                return -1;
            }
            int bound = slash >= 0 && slash < firstAt ? slash : firstAt;
            int colon = bound - 1;
            while (at(colon) != ':') {
                colon--;
            }
            if (colon + 1 == lastAt || isMasked(colon + 1, lastAt)) {
                return -1;
            }
            out.append(text, start, colon + 1).append(MASK);
            return lastAt;
        }

        /** Where the URL read from {@code from} ends: at a blank or a {@code ?}. */
        private int oracleEnd(int from) {
            int end = from;
            while (end < length && !Character.isWhitespace(at(end)) && at(end) != '?') {
                end++;
            }
            return end;
        }

        /**
         * The first {@code @} after the blank or the {@code ?} at {@code end} that ended the URL whose scheme ends at
         * {@code keyEnd}, when what came before it is {@code user/} and the password goes on: no {@code //} authority,
         * no {@code =} between, and the {@code @} on the same line, before the next {@code jdbc:}. {@code -1}
         * otherwise.
         */
        private int atAfterOracleBreak(int keyEnd, int end) {
            int slash = indexOf('/', keyEnd, end);
            int limit = end;
            while (limit < length && !isLineEnd(at(limit)) && !isJdbc(limit, limit + JDBC.length())) {
                limit++;
            }
            oracleReadTo = limit;
            if (slash < 0 || opensAuthority(keyEnd, slash)) {
                return -1;
            }
            int user = slash - 1;
            while (at(user) != ':') {
                user--;
            }
            int firstAt = indexOf('@', end, limit);
            return user + 1 == slash || firstAt < 0 || indexOf('=', end, firstAt) >= 0 ? -1 : firstAt;
        }

        /** Whether the {@code /} at {@code slash} opens a {@code //} that only names precede after {@code colon}. */
        private boolean opensAuthority(int colon, int slash) {
            if (at(slash + 1) != '/') {
                return false;
            }
            for (int i = colon + 1; i < slash; i++) {
                if (!isSchemeChar(at(i))) {
                    return false;
                }
            }
            return true;
        }

        private static boolean isSchemeChar(char c) {
            return Character.isLetterOrDigit(c) || c == '+' || c == '.' || c == ':' || c == '-';
        }

        /**
         * Whether {@code c}, at {@code i}, ends the authority looked at for user info: a blank, a {@code "}, a
         * {@code <} or a {@code >}, which a URL cannot hold, a {@code ?} or a {@code #} once a path started, or a
         * {@code ,} that starts another URL.
         */
        private boolean endsAuthority(char c, boolean path, int i) {
            return Character.isWhitespace(c) || c == '"' || c == '<' || c == '>' || (path && (c == '?' || c == '#'))
                    || (c == ',' && opensUrl(i + 1));
        }

        /** Whether a URL starts at {@code from}: names and colons, such as {@code jdbc:mysql:}, then {@code //}. */
        private boolean opensUrl(int from) {
            int i = from;
            while (i < length && isSchemeChar(at(i))) {
                i++;
            }
            return i > from && at(i - 1) == ':' && at(i) == '/' && at(i + 1) == '/';
        }

        /** Whether {@code [from, to)} is not empty and holds nothing but {@code *} and {@code :}: masked already. */
        private boolean isMasked(int from, int to) {
            for (int i = from; i < to; i++) {
                char c = at(i);
                if (c != '*' && c != ':') {
                    return false;
                }
            }
            return from < to;
        }

        private boolean isJdbc(int start, int keyEnd) {
            return start >= oracleReadTo && keyEnd - start == JDBC.length()
                    && text.regionMatches(true, start, JDBC, 0, JDBC.length()) && at(keyEnd) == ':';
        }

        /** {@code --db-password xyz}: the option and its blanks kept, its argument, one word, masked. */
        private int option(int start, int argument) {
            out.append(text, start, argument).append(MASK);
            int end = argument;
            while (end < length && !Character.isWhitespace(at(end))) {
                end++;
            }
            return end;
        }

        private int skipWhitespace(int from) {
            int i = from;
            while (i < length && Character.isWhitespace(at(i))) {
                i++;
            }
            return i;
        }

        /** The quote that closes the one at {@code open}, past a backslash escape in JSON; {@code -1} if none. */
        private int closingQuote(int open, boolean json) {
            char quote = at(open);
            int i = open + 1;
            while (i < length) {
                char c = at(i);
                if (c == quote) {
                    return i;
                }
                i += json && c == '\\' ? 2 : 1;
            }
            return -1;
        }

        /**
         * Where the masked part ends after a value that ends at {@code end}: up to the last fragment that follows it,
         * the entries in between included, before the next entry that holds a secret {@code key=}.
         */
        private int fragmentsAfter(int end) {
            if (style == NONE) {
                return end;
            }
            int masked = end;
            int cursor = end;
            while (cursor < length && at(cursor) == style) {
                int next = entryEnd(cursor + 1, blankEnds);
                if (next < 0) {
                    return length;
                }
                if (isFragment(cursor + 1, next)) {
                    masked = next;
                } else if (holdsSecretAssignment(cursor + 1, next)) {
                    break;
                }
                cursor = next;
            }
            return masked;
        }

        /**
         * Where the entry that starts at {@code from} ends: the next separator of the style outside braces, a blank of
         * a message outside braces, or the end of the text; {@code -1} when a brace is not balanced. With
         * {@code blankEnds} {@code false} a blank does not end it, but a line break does.
         */
        private int entryEnd(int from, boolean blanks) {
            int depth = 0;
            for (int i = from; i < length; i++) {
                char c = at(i);
                if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth < 0) {
                        return -1;
                    }
                } else if (depth == 0 && endsEntry(c, blanks)) {
                    return i;
                }
            }
            return depth == 0 ? length : -1;
        }

        private boolean endsEntry(char c, boolean blanks) {
            return (style != NONE && c == style) || (blanks ? Character.isWhitespace(c) : isLineEnd(c) && blankEnds);
        }

        /** Whether the entry {@code [from, to)} may be the rest of a value: not empty, and with no key before an =. */
        private boolean isFragment(int from, int to) {
            if (from == to) {
                return false;
            }
            int equals = indexOf('=', from, to);
            return equals < 0 || text.substring(from, equals).isBlank();
        }

        /** Whether the entry {@code [from, to)} holds a secret {@code key=} anywhere: it masks what follows itself. */
        private boolean holdsSecretAssignment(int from, int to) {
            int i = from;
            while (i < to) {
                if (isKeyChar(at(i))) {
                    int keyEnd = keyEnd(i, to);
                    if (isSecretAssignment(i, keyEnd, to)) {
                        return true;
                    }
                    i = keyEnd;
                } else {
                    i++;
                }
            }
            return false;
        }

        /** Whether the key {@code [start, keyEnd)} names a secret and an {@code =} follows it, before {@code to}. */
        private boolean isSecretAssignment(int start, int keyEnd, int to) {
            int next = keyEnd;
            while (next < to && isBlank(at(next))) {
                next++;
            }
            return next < to && at(next) == '=' && isSecret(start, keyEnd);
        }

        private int indexOf(char c, int from, int to) {
            for (int i = from; i < to; i++) {
                if (at(i) == c) {
                    return i;
                }
            }
            return -1;
        }

        /** The last {@code c} in {@code [from, to)}, {@code from} itself holding one. */
        private int lastIndexOf(char c, int from, int to) {
            int i = to - 1;
            while (i > from && at(i) != c) {
                i--;
            }
            return i;
        }

        private static boolean isKeyChar(char c) {
            return Character.isLetterOrDigit(c) || c == '_' || c == '.' || c == '-' || c == '%';
        }

        private static boolean isBlank(char c) {
            return c == ' ' || c == '\t';
        }

        private static boolean isQuote(char c) {
            return c == '\'' || c == '"';
        }

        private static boolean isLineEnd(char c) {
            return c == '\n' || c == '\r';
        }
    }
}

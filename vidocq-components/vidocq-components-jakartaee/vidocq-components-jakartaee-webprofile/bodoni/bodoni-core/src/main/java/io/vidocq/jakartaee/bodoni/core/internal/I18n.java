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

package io.vidocq.jakartaee.bodoni.core.internal;

import java.text.DateFormat;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.MissingResourceException;
import java.util.ResourceBundle;
import java.util.Set;

import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.jsp.PageContext;
import jakarta.servlet.jsp.jstl.core.Config;
import jakarta.servlet.jsp.jstl.fmt.LocalizationContext;

/**
 * The internationalisation algorithms shared by the {@code fmt:} tags: preferred locales
 * (Tags 3.0 §8.2.1), resource bundle determination (§8.3), response locale and encoding
 * (§8.4) and formatting locale lookup (§9.3).
 */
public final class I18n {

    /** Session attribute holding the response character encoding (§8.4). */
    public static final String REQUEST_CHARSET = "jakarta.servlet.jsp.jstl.fmt.request.charset";

    private static final String ACCEPT_LANGUAGE = "Accept-Language";

    /**
     * The number of distinct browser-based locales a request contributes to the preferred locales
     * (§8.2.1): the first ones in the request's order, the others ignored. A browser names a
     * handful. Each one may cost a resource bundle lookup per basename, and the JDK keeps every
     * miss in its bundle cache for the life of the class loader, so a client must not be able to
     * add hundreds of them per request.
     */
    static final int MAX_PREFERRED_LOCALES = 16;

    /**
     * The languages a browser-based locale may name: the two-letter ISO 639 codes of
     * {@link Locale#getISOLanguages()}, and every language the JDK has locale data for (which
     * brings the three-letter codes the JDK knows).
     */
    private static final Set<String> LANGUAGES = languages();

    /**
     * The language, script and country combinations the JDK has locale data for, without variant
     * or extension: the only ones a browser-based locale keeps beyond its language. Keyed by
     * {@link #key}, so that a client's ill-formed country never goes through {@link Locale.Builder}.
     */
    private static final Map<String, Locale> KNOWN_COMBINATIONS = knownCombinations();

    private static final List<Locale> NUMBER_LOCALES = List.of(NumberFormat.getAvailableLocales());
    private static final List<Locale> DATE_LOCALES = List.of(DateFormat.getAvailableLocales());
    private static final List<Locale> MESSAGE_LOCALES = intersection(NUMBER_LOCALES, DATE_LOCALES);

    /** The §9.3.2 indexes of the three available locale sets, built once. */
    private static final Map<List<Locale>, LocaleIndex> INDEXES = indexes(NUMBER_LOCALES, DATE_LOCALES,
            MESSAGE_LOCALES);

    private I18n() {
    }

    /** @return the locales supported by {@link NumberFormat} (§9.3.1), unmodifiable */
    public static List<Locale> numberLocales() {
        return NUMBER_LOCALES;
    }

    /** @return the locales supported by {@link DateFormat} (§9.3.1), unmodifiable */
    public static List<Locale> dateLocales() {
        return DATE_LOCALES;
    }

    /** @return the locales supported by both number and date formatting (§8.8), unmodifiable */
    public static List<Locale> messageLocales() {
        return MESSAGE_LOCALES;
    }

    /**
     * The preferred locales of a page (§8.2.1): the configured locale when set
     * (application-based), else the request's locales in order (browser-based). An HTTP
     * request without an {@code Accept-Language} header has no browser-based locales: the
     * container then answers {@code getLocales()} with its own default locale, and the
     * algorithms of §8.3.2 and §9.3 never consider the default locale of the runtime.
     *
     * <p>The browser-based locales come from the client, so each one is first reduced to a locale
     * the JDK knows (see {@link #known}) or skipped; a repeated one is then kept once, and no more
     * than {@link #MAX_PREFERRED_LOCALES} are kept.
     *
     * @throws IllegalArgumentException when the configured locale is malformed
     */
    public static List<Locale> preferredLocales(PageContext pc) {
        Locale configured = Locales.of(Config.find(pc, Config.FMT_LOCALE));
        if (configured != null) {
            return List.of(configured);
        }
        ServletRequest request = pc.getRequest();
        if (request instanceof HttpServletRequest http && isBlank(http.getHeader(ACCEPT_LANGUAGE))) {
            return List.of();
        }
        Set<Locale> preferred = new LinkedHashSet<>();
        Enumeration<Locale> locales = request.getLocales();
        while (preferred.size() < MAX_PREFERRED_LOCALES && locales.hasMoreElements()) {
            Locale locale = known(locales.nextElement());
            if (locale != null) {
                preferred.add(locale);
            }
        }
        return List.copyOf(preferred);
    }

    /**
     * Reduces a browser-based locale to one the JDK knows, so that the locales a client can make
     * reach {@code ResourceBundle.getBundle} form a fixed set (about 1,200 on JDK 25; the JDK keeps every
     * miss in its bundle cache): the variant and the extensions are dropped; the script and the
     * country are kept together, or the country alone, or the script alone, when the JDK has
     * locale data for that combination with the language, else the language stands alone
     * ({@code fr-JP} is {@code fr}). The root locale is kept.
     *
     * @return the reduced locale, or {@code null} when the language is not one of {@link #LANGUAGES}
     */
    private static Locale known(Locale locale) {
        if (locale == null || Locale.ROOT.equals(locale)) {
            return locale;
        }
        String language = locale.getLanguage();
        if (!LANGUAGES.contains(language)) {
            return null;
        }
        String script = locale.getScript();
        String country = locale.getCountry();
        for (String key : List.of(key(language, script, country), key(language, "", country),
                key(language, script, ""))) {
            Locale reduced = KNOWN_COMBINATIONS.get(key);
            if (reduced != null) {
                return reduced;
            }
        }
        return Locale.of(language);
    }

    private static String key(String language, String script, String country) {
        return language + '_' + script + '_' + country;
    }

    /**
     * First-level bundle lookup (§8.3.1) for one locale, without the JVM default locale
     * and without the root bundle.
     *
     * @return the bundle, or {@code null} when none matches or only the root bundle does
     */
    public static ResourceBundle lookup(String basename, Locale locale) {
        ResourceBundle bundle = load(basename, locale);
        return bundle == null || bundle.getLocale().getLanguage().isEmpty() ? null : bundle;
    }

    /**
     * Determines the localization context for a basename (§8.3.2).
     *
     * @return a context holding the bundle and the preferred (or fallback) locale that led
     *         to it, the root bundle without locale, or an empty context
     * @throws IllegalArgumentException when the configured locale or fallback locale is malformed
     */
    public static LocalizationContext determine(PageContext pc, String basename) {
        if (basename == null || basename.isEmpty()) {
            return new LocalizationContext();
        }
        List<Locale> candidates = new ArrayList<>(preferredLocales(pc));
        Locale fallback = Locales.of(Config.find(pc, Config.FMT_FALLBACK_LOCALE));
        if (fallback != null) {
            candidates.add(fallback);
        }
        for (Locale candidate : candidates) {
            ResourceBundle bundle = lookup(basename, candidate);
            if (bundle != null) {
                return new LocalizationContext(bundle, candidate);
            }
        }
        ResourceBundle root = load(basename, Locale.ROOT);
        return root == null ? new LocalizationContext() : new LocalizationContext(root, null);
    }

    /**
     * Sets the response locale and, if a session exists and has not been invalidated, records
     * the resulting response character encoding in it (§8.4). Never creates a session.
     */
    public static void setResponseLocale(PageContext pc, Locale locale) {
        if (locale == null) {
            return;
        }
        pc.getResponse().setLocale(locale);
        if (pc.getRequest() instanceof HttpServletRequest http) {
            HttpSession session = http.getSession(false);
            if (session != null) {
                try {
                    session.setAttribute(REQUEST_CHARSET, pc.getResponse().getCharacterEncoding());
                } catch (IllegalStateException _) {
                    // invalidated session: behave as if there were none
                }
            }
        }
    }

    /**
     * Finds the formatting locale (§9.3.3): the first preferred locale, then the fallback
     * locale, that matches an available locale.
     *
     * @return the matching available locale, or {@code null}
     * @throws IllegalArgumentException when the configured locale or fallback locale is malformed
     */
    public static Locale formattingLocale(PageContext pc, List<Locale> available) {
        List<Locale> candidates = new ArrayList<>(preferredLocales(pc));
        Locale fallback = Locales.of(Config.find(pc, Config.FMT_FALLBACK_LOCALE));
        if (fallback != null) {
            candidates.add(fallback);
        }
        LocaleIndex index = INDEXES.get(available);
        if (index == null) {
            index = new LocaleIndex(available);
        }
        for (Locale candidate : candidates) {
            Locale match = index.match(candidate);
            if (match != null) {
                return match;
            }
        }
        return null;
    }

    /**
     * The §9.3.2 matches of a list of available locales, indexed so that matching a candidate
     * costs three map lookups: each map keeps the first available locale of its key, the one the
     * linear passes over the list found.
     */
    private static final class LocaleIndex {

        private final Map<Locale, Locale> exact = new HashMap<>();
        private final Map<Locale, Locale> byLanguageAndCountry = new HashMap<>();
        private final Map<String, Locale> byLanguageAlone = new HashMap<>();

        LocaleIndex(List<Locale> available) {
            for (Locale a : available) {
                exact.putIfAbsent(a, a);
                if (a.getCountry().isEmpty()) {
                    byLanguageAlone.putIfAbsent(a.getLanguage(), a);
                } else {
                    byLanguageAndCountry.putIfAbsent(Locale.of(a.getLanguage(), a.getCountry()), a);
                }
            }
        }

        /** §9.3.2 match order: language, country and variant; language and country; language alone. */
        Locale match(Locale wanted) {
            Locale found = exact.get(wanted);
            if (found == null && !wanted.getCountry().isEmpty()) {
                found = byLanguageAndCountry.get(Locale.of(wanted.getLanguage(), wanted.getCountry()));
            }
            return found != null ? found : byLanguageAlone.get(wanted.getLanguage());
        }
    }

    private static Map<List<Locale>, LocaleIndex> indexes(List<Locale> number, List<Locale> date,
            List<Locale> message) {
        // Keyed by identity: hashing a list of a thousand locales on every lookup is the cost this avoids.
        IdentityHashMap<List<Locale>, LocaleIndex> indexes = new IdentityHashMap<>();
        indexes.put(number, new LocaleIndex(number));
        indexes.put(date, new LocaleIndex(date));
        indexes.put(message, new LocaleIndex(message));
        return Collections.unmodifiableMap(indexes);
    }

    private static Set<String> languages() {
        Set<String> languages = new HashSet<>(List.of(Locale.getISOLanguages()));
        for (Locale locale : Locale.getAvailableLocales()) {
            if (!locale.getLanguage().isEmpty()) {
                languages.add(locale.getLanguage());
            }
        }
        return Set.copyOf(languages);
    }

    private static Map<String, Locale> knownCombinations() {
        Map<String, Locale> known = new HashMap<>();
        for (Locale locale : Locale.getAvailableLocales()) {
            if (!locale.getLanguage().isEmpty()) {
                known.computeIfAbsent(key(locale.getLanguage(), locale.getScript(), locale.getCountry()),
                        k -> new Locale.Builder().setLanguage(locale.getLanguage()).setScript(locale.getScript())
                                .setRegion(locale.getCountry()).build());
            }
        }
        return Map.copyOf(known);
    }

    /**
     * Loads a bundle through the context class loader without ever falling back to the JVM
     * default locale. {@code ResourceBundle.Control} (and its no-fallback variant) is not
     * supported for callers in a named module, so a bundle that the JDK took from the
     * default locale's candidate chain is recognised and discarded instead.
     */
    private static ResourceBundle load(String basename, Locale locale) {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) {
            loader = ClassLoader.getSystemClassLoader();
        }
        ResourceBundle bundle;
        try {
            bundle = ResourceBundle.getBundle(basename, locale, loader);
        } catch (MissingResourceException _) {
            return null;
        }
        return inCandidateChain(bundle.getLocale(), locale) ? bundle : null;
    }

    /** Whether {@code found} is the root locale or a prefix of {@code wanted}'s candidate chain. */
    private static boolean inCandidateChain(Locale found, Locale wanted) {
        if (found.getLanguage().isEmpty()) {
            return true;
        }
        return found.getLanguage().equals(wanted.getLanguage())
                && (found.getCountry().isEmpty() || found.getCountry().equals(wanted.getCountry()))
                && (found.getVariant().isEmpty() || found.getVariant().equals(wanted.getVariant()));
    }

    /** The locales of {@code first} that {@code second} also holds; either may repeat a locale. */
    static List<Locale> intersection(List<Locale> first, List<Locale> second) {
        Set<Locale> other = new HashSet<>(second);
        return first.stream().filter(other::contains).distinct().toList();
    }

    private static boolean isBlank(String text) {
        return text == null || text.isBlank();
    }
}

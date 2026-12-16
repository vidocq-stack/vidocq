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
package io.vidocq.runtime.extensions.essentials.devconsole;

import io.vidocq.runtime.spi.config.VidocqConfig;
import io.vidocq.runtime.spi.devconsole.DevConsolePanel;
import io.vidocq.runtime.spi.devconsole.PanelAction;
import io.vidocq.runtime.spi.devconsole.PanelSample;
import io.vidocq.runtime.spi.report.LaunchMode;
import io.vidocq.runtime.spi.report.LineText;
import io.vidocq.runtime.spi.report.ReportAnomaly;
import io.vidocq.runtime.spi.report.ReportLine;
import io.vidocq.runtime.spi.report.ReportSection;
import io.vidocq.runtime.spi.report.StartupReportContext;
import io.vidocq.runtime.spi.report.StartupReportSection;
import io.vidocq.runtime.spi.report.StartupReportView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The console's own {@code config} panel, shown after the contributed panels and before the {@linkplain CdiPanel CDI
 * container}: which keys the application sets, which source each value comes from, and which keys nothing reads.
 *
 * <ul>
 *   <li><b>Boot facts:</b> a summary, such as {@code 12 keys: 5 of the application, 6 vidocq.*, 1 mp.*; 4 sources};
 *       then {@code sources}, each with its ordinal, in lookup order; {@code values}, what is shown of them;
 *       {@code status}, what the last column means; {@code keys left out} when the table could not show every key;
 *       and {@code source}.</li>
 *   <li><b>Table</b> {@code keys}: key, value, type, in a dev launch the edit of the key's value in place, then
 *       status, source and ordinal: what a developer acts on first. The application's keys first, then
 *       {@code vidocq.*}, then {@code mp.*}, {@value ConfigInventory#MAX_ROWS} rows at most (see
 *       {@link ConfigInventory} for which keys). No key is written absent.</li>
 *   <li><b>Actions</b>, in a dev launch only: {@code override} and {@code reset} (below).</li>
 * </ul>
 *
 * <p><b>Values.</b> In a dev launch only, and made safe in this JVM before anything reaches the page: a key whose
 * last segment names a secret reads {@code configured}, and a URL loses its credentials (see {@link ConfigValues}).
 * Outside a dev launch, every value reads {@code not shown outside dev}; the keys and their sources are still listed.
 *
 * <p><b>Status.</b> What the key audit of the boot, {@code VIDOCQ-CFG-003}, says of the key: {@code unused} when an
 * anomaly of that code names it, {@code claimed} when it falls under a namespace the audit covers, that is one the
 * core or a loaded extension reads, and {@code not audited} otherwise. The panel reads it from the startup report,
 * the anomalies and the {@code audited} namespaces of the core's {@code configuration} section, rather than from the
 * extensions themselves, which the console cannot reach. The report is written after every {@code onStart}, the
 * console's included, so the status reads {@code report not written yet} until then; the first sample that finds
 * the report computes the rows once and keeps them. A key the console overrode reads {@value #OVERRIDDEN}.
 *
 * <p><b>Type.</b> What {@link ConfigTypes} knows: the key descriptions the jars ship for {@code vidocq.*}, then the
 * {@code @ConfigProperty} injection points of the application; empty when nothing says. The edit cell,
 * {@code override {"key": ..., "value": ..., "$edit": "value", "$shape": {"value": {...}}, "$undo": "reset"}}, turns
 * the value cell of its row into a field that sends {@code override} for the key, starting from its value, a secret
 * or a URL shown without its credentials left for the user to type ({@value #MASKED}); its shape tells the page which
 * field fits the value: a choice of {@code true} and {@code false}, a number, a list of the allowed values, a text
 * with the forms of a duration (the edit column and the {@code $shape} convention of {@code dev-console-panels.adoc}).
 * A key the console overrode is {@code "$changed": true}, which gives its row a button that sends {@code reset}; a
 * key {@code override} refuses has an empty cell, and no edit.
 *
 * <p><b>Override and reset.</b> {@code override} sets the key as a system property, which both configuration
 * engines read above every file, then asks the {@code vidocq:dev} reload loop for a swap: the application boots
 * again in the same JVM, which keeps the property. Before that, it refuses, with one line and no reload, a value
 * that is not of the key's type, or empty or padded for a key of a type other than a plain string
 * ({@link ConfigTypes#refusal(String, String, boolean)}); a key the launch mode, the dev launch or the console rests
 * on, however it is spelled ({@code vidocq.launch.mode}, {@code vidocq.profile}, {@code mp.config.profile},
 * {@code vidocq.config.*}, {@code vidocq.dev.*}, {@code vidocq.app.*}, {@code vidocq.devconsole.*}, {@code java.*},
 * {@code jdk.*}, {@code sun.*}: overriding one could leave no console to reset it from); and any override in a
 * launch without the reload loop, where it would apply at the next start only. {@code reset} puts back what the
 * property held before the first override, the launch's {@code -D} or nothing, and swaps too. The overrides live in
 * this JVM ({@link ConfigOverrides}): a swap after a source change keeps them, a new JVM drops them. The line an action
 * returns never quotes a secret key's value, and quotes a URL without its credentials.
 *
 * <p>The configuration is read once, in the console's {@code onStart}: it does not change during a boot, and a dev
 * reload boots again. The panel keeps strings only and is dropped with the console's snapshot in {@code onStop}.
 */
final class ConfigPanel implements DevConsolePanel {

    /** The panel's id, reserved by the core for the console. */
    static final String ID = "config";

    private static final String SOURCE = "source";
    private static final String KEY = "key";
    private static final String VALUE = "value";

    private static final String ORDINAL = "ordinal";
    private static final String STATUS = "status";
    private static final String TYPE = "type";

    /** The ids of the actions, which the edit cells name. */
    private static final String OVERRIDE = "override";
    private static final String RESET = "reset";

    /**
     * The columns of the {@code keys} table in a dev launch: what a developer acts on first, so that it stays in
     * sight in a panel narrower than the table, where the value comes from last.
     */
    static final List<String> COLUMNS = List.of(KEY, VALUE, TYPE, PanelSample.EDIT_COLUMN, STATUS, SOURCE, ORDINAL);
    /** The columns outside a dev launch: the same without the edit. */
    static final List<String> COLUMNS_SHOWN_OUTSIDE_DEV = List.of(KEY, VALUE, TYPE, STATUS, SOURCE, ORDINAL);

    /** The code of the key audit's anomaly: a configured key that nothing reads. */
    static final String UNREAD_KEY = "VIDOCQ-CFG-003";

    static final String UNUSED = "unused";
    static final String CLAIMED = "claimed";
    static final String NOT_AUDITED = "not audited";
    static final String NOT_WRITTEN = "report not written yet";
    static final String OVERRIDDEN = "overridden in the console";

    /** What an edit carries in place of a value the table does not show as it is: the page starts it empty. */
    static final String MASKED = "***";

    /** A segment of a key: a name or a quoted name ({@code "jdbc/orders"}), followed by any {@code [index]}. */
    private static final String SEGMENT = "(?:[A-Za-z0-9_-]+|\"[^\"\\\\\\p{Cntrl}]+\")(?:\\[\\d+])*";
    /** A key as a configuration writes it: an optional {@code %profile.}, then segments separated by dots. */
    static final String KEY_PATTERN = "(%[A-Za-z0-9_-]+\\.)?" + SEGMENT + "(?:\\." + SEGMENT + ")*";
    /** Any text, line breaks included; the console caps it at 200 characters. */
    static final String VALUE_PATTERN = "(?s).*";

    /**
     * The keys the dev launch or the console rests on, by prefix or whole: never overridden from the console. The
     * launch mode reads {@code vidocq.launch.mode} and the profile, {@code vidocq.profile} or else
     * {@code mp.config.profile}: {@code prod} or {@code test} boot without the console, and nothing could reset them.
     * {@code vidocq.config.file} and {@code vidocq.config.dir} name a file that could switch the console off; the
     * console's own {@code vidocq.devconsole.*}, the dev launch's {@code vidocq.dev.*} and {@code vidocq.app.*}, and
     * the JVM's own properties are the launch itself.
     */
    private static final List<String> RESERVED_PREFIXES = List.of("vidocq.dev.", "vidocq.app.", "vidocq.devconsole.",
            "vidocq.config.", "java.", "jdk.", "sun.");
    private static final Set<String> RESERVED_KEYS = Set.of("vidocq.launch.mode", "vidocq.profile",
            "mp.config.profile");
    private static final String LIFETIME = "until vidocq:dev starts a new JVM, on a change of the dependencies or"
            + " with vidocq.dev.hotReload=false";
    private static final String RELOADS = ": the application reloads";

    private static final String KEYS = "keys";
    private static final String NONE = "none";
    /** How the key audit's message quotes the key: {@code Configuration key 'vidocq.x' is read by nothing...}. */
    private static final String QUOTE_START = "Configuration key '";
    private static final String QUOTE_END = "' is read by nothing";

    /** What the configuration held at boot, or {@code null} when there was none to read. */
    private final ConfigInventory inventory;
    /** The startup report of the boot, once written. */
    private final Supplier<Optional<StartupReportView>> report;
    /** The rows with their status, once the report was found; {@code null} until then. */
    private final AtomicReference<List<List<String>>> audited = new AtomicReference<>();
    /** The type of each key. */
    private final ConfigTypes types;
    /** The overrides of this JVM. */
    private final ConfigOverrides overrides;
    /** How to ask the reload loop for a swap. */
    private final ReloadSignal reload;

    /**
     * A panel that knows no type and cannot reload.
     *
     * @param inventory what the configuration held at boot, or {@code null} when there was none
     * @param report    the startup report of the boot, once written
     */
    ConfigPanel(ConfigInventory inventory, Supplier<Optional<StartupReportView>> report) {
        this(inventory, report, ConfigTypes.NONE, ConfigOverrides.JVM, ReloadSignal.of(null));
    }

    /**
     * @param inventory what the configuration held at boot, or {@code null} when there was none
     * @param report    the startup report of the boot, once written
     * @param types     the type of each key
     * @param overrides the overrides of this JVM
     * @param reload    how to ask the reload loop for a swap
     */
    ConfigPanel(ConfigInventory inventory, Supplier<Optional<StartupReportView>> report, ConfigTypes types,
                ConfigOverrides overrides, ReloadSignal reload) {
        this.inventory = inventory;
        this.report = report;
        this.types = types;
        this.overrides = overrides;
        this.reload = reload;
    }

    /**
     * The panel of {@code config}, read now.
     *
     * @param config the configuration of the boot, or {@code null}
     * @param mode   the launch mode: the values are shown in {@link LaunchMode#DEV} only
     * @param report the startup report of the boot, once written
     */
    static ConfigPanel of(VidocqConfig config, LaunchMode mode, Supplier<Optional<StartupReportView>> report) {
        return of(config, mode, report, ConfigTypes.NONE, ConfigOverrides.JVM, ReloadSignal.of(null));
    }

    /**
     * The panel of {@code config}, read now, with its types, overrides and reload.
     *
     * @param config    the configuration of the boot, or {@code null}
     * @param mode      the launch mode: the values are shown, and the actions offered, in {@link LaunchMode#DEV} only
     * @param report    the startup report of the boot, once written
     * @param types     the type of each key
     * @param overrides the overrides of this JVM, listed in the table
     * @param reload    how to ask the reload loop for a swap
     */
    static ConfigPanel of(VidocqConfig config, LaunchMode mode, Supplier<Optional<StartupReportView>> report,
                          ConfigTypes types, ConfigOverrides overrides, ReloadSignal reload) {
        return new ConfigPanel(config == null ? null : ConfigInventory.read(config, mode, overrides.keys()), report,
                types, overrides, reload);
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String title() {
        return "Configuration";
    }

    /** The counts, the sources in lookup order, and what the values and the status show. Never a value. */
    @Override
    public void contribute(StartupReportContext context, StartupReportSection section) {
        ConfigInventory held = inventory;
        if (held == null) {
            section.summary("not available: no configuration");
            return;
        }
        section.summary(count(held.keys(), "key") + ": " + held.application() + " of the application, "
                        + held.vidocq() + " vidocq.*, " + held.mp() + " mp.*; "
                        + count(held.sources().size(), SOURCE))
                .list("sources", held.sources())
                .row("values", held.valuesShown() ? "shown, a secret as configured and a URL without its credentials"
                        : ConfigValues.NOT_SHOWN)
                .row(STATUS, "unused: named by a VIDOCQ-CFG-003 anomaly; claimed: under a namespace the core or an"
                        + " extension reads; not audited: any other key; " + OVERRIDDEN + ": set from this page");
        if (held.valuesShown()) {
            List<String> keys = overrides.keys();
            section.row("overrides", (keys.isEmpty() ? "none; an override lasts " : String.join(", ", keys) + "; ")
                    + LIFETIME);
        }
        if (held.keys() > held.rows().size()) {
            section.row("keys left out", (held.keys() - held.rows().size()) + ", past the "
                    + ConfigInventory.MAX_ROWS + " rows the table shows");
        }
        section.row(SOURCE, "the configuration sources, read once at boot: each key's raw value in the first"
                + " source that has one");
    }

    /** The {@code keys} table, its status read from the report once it is written. */
    @Override
    public void sample(PanelSample sample) {
        ConfigInventory held = inventory;
        if (held == null) {
            return;
        }
        if (held.rows().isEmpty()) {
            sample.absent(KEYS, NONE);
            return;
        }
        sample.table(KEYS, held.valuesShown() ? COLUMNS : COLUMNS_SHOWN_OUTSIDE_DEV, rows(held));
    }

    /** The rows with their status: kept once the report is found, the inventory's with no status until then. */
    private List<List<String>> rows(ConfigInventory held) {
        List<List<String>> kept = audited.get();
        if (kept != null) {
            return kept;
        }
        Optional<StartupReportView> written;
        try {
            written = report.get();
        } catch (RuntimeException _) {
            written = Optional.empty();
        }
        if (written.isEmpty()) {
            return completed(held, key -> NOT_WRITTEN);
        }
        List<List<String>> rows = completed(held, Audit.of(written.get())::status);
        audited.set(rows);
        return rows;
    }

    /**
     * The inventory's rows, each {@code key, source, ordinal, value}, in the order of {@link #COLUMNS}, or of
     * {@link #COLUMNS_SHOWN_OUTSIDE_DEV} when the values are not shown: with their type, their replay when the
     * values are shown, and their status.
     */
    private List<List<String>> completed(ConfigInventory held, UnaryOperator<String> status) {
        List<List<String>> out = new ArrayList<>(held.rows().size());
        for (List<String> row : held.rows()) {
            String key = row.getFirst();
            String value = row.get(3);
            List<String> cells = new ArrayList<>(COLUMNS.size());
            cells.add(key);
            cells.add(value);
            cells.add(types.type(key));
            if (held.valuesShown()) {
                cells.add(edit(key, held.notAsIs().contains(key) ? MASKED : value));
            }
            cells.add(overrides.contains(key) ? OVERRIDDEN : status.apply(key));
            cells.add(row.get(1));
            cells.add(row.get(2));
            out.add(List.copyOf(cells));
        }
        return List.copyOf(out);
    }

    /**
     * {@code override {"key":..., "value":..., "$edit":"value", "$shape":{"value":...}, "$undo":"reset"}}, with
     * {@code "$changed": true} for a key the console overrode: the edit of the value in place, the cell of the
     * {@value PanelSample#EDIT_COLUMN} column. Empty for a key {@code override} refuses: the row offers no edit.
     */
    private String edit(String key, String value) {
        if (reserved(key)) {
            return "";
        }
        JsonWriter out = new JsonWriter().beginObject().name(KEY).value(key).name(VALUE).value(value)
                .name("$edit").value(VALUE);
        if (types.hasShape(key)) {
            out.name("$shape").beginObject().name(VALUE);
            types.writeShape(key, out);
            out.endObject();
        }
        out.name("$undo").value(RESET);
        if (overrides.contains(key)) {
            out.name("$changed").value(true);
        }
        return OVERRIDE + " " + out.endObject();
    }

    /**
     * {@code override} and {@code reset}; the console asks for them in a dev launch only. The page reaches both from
     * the rows of the table: {@code override}'s label names the line that sets a key the table does not list, and
     * {@code reset}'s the button of a row the console overrode.
     */
    @Override
    public List<PanelAction> actions() {
        PanelAction.Argument key = PanelAction.Argument.matching(KEY, "Key", KEY_PATTERN);
        return List.of(
                new PanelAction(OVERRIDE, "Set another key", null,
                        List.of(key, PanelAction.Argument.matching(VALUE, "Value", VALUE_PATTERN)),
                        this::override, null, "Sets the key as a system property, above every file, and reloads the"
                        + " application, which keeps it " + LIFETIME + ". A value not of the key's type is refused"
                        + " without a reload."),
                new PanelAction(RESET, "Reset to the launch value", null, List.of(key), this::reset, null,
                        "Puts back what the launch gave the key, or nothing, and reloads the application."));
    }

    /**
     * Whether {@code key}, however it is spelled, is one the dev launch or the console rests on, which
     * {@code override} refuses.
     */
    static boolean reserved(String key) {
        // the key the configuration reads, whatever its spelling: a profile, quotes, indexes, capitals
        String plain = ConfigValues.plainKey(key).toLowerCase(Locale.ROOT);
        return RESERVED_KEYS.contains(plain) || RESERVED_PREFIXES.stream().anyMatch(plain::startsWith);
    }

    /** Checks the key and the value, sets the property, and asks for a swap. */
    PanelAction.ActionResult override(Map<String, String> arguments) {
        String key = arguments.get(KEY);
        String value = arguments.get(VALUE);
        if (!LineText.safe(key)) {
            // a quoted segment takes a NEL, a line separator, a C1 control or a bidirectional override: the key
            // would split the reload request and reach the reload loop's log as it is
            return refused("not overridden: the key holds a control, format or line separator character");
        }
        if (reserved(key)) {
            return refused("not overridden: " + key + " is one the dev launch or the console rests on");
        }
        if (!reload.available()) {
            return refused("not overridden: no reload loop in this launch, the value would apply at the next start"
                    + " only; run the application with vidocq:dev");
        }
        boolean secret = ConfigValues.isSecretKey(key);
        Optional<String> refusal = types.refusal(key, value, secret);
        if (refusal.isPresent()) {
            return refused("not overridden: " + (secret ? "the value" : "'" + ConfigValues.withoutCredentials(value)
                    + "'") + " " + refusal.get());
        }
        String previous = overrides.contains(key) ? overrides.current(key) : null;
        overrides.set(key, value);
        try {
            reload.swap("config override " + key);
        } catch (IOException | RuntimeException failed) {
            undo(key, previous);
            return refused("not overridden: the reload could not be asked for (" + failed.getClass().getName()
                    + ")");
        }
        return PanelAction.ActionResult.of(secret ? key + " overridden" + RELOADS
                : key + " = " + ConfigValues.withoutCredentials(value) + RELOADS);
    }

    /** Takes back an override whose reload could not be asked for: the previous override, or the launch's value. */
    private void undo(String key, String previous) {
        if (previous != null) {
            overrides.set(key, previous);
        } else {
            overrides.reset(key);
        }
    }

    /** Puts back the launch's value of the key, and asks for a swap. */
    PanelAction.ActionResult reset(Map<String, String> arguments) {
        String key = arguments.get(KEY);
        if (!overrides.contains(key)) {
            return refused("not reset: " + key + " is not overridden in the console");
        }
        if (!reload.available()) {
            return refused("not reset: no reload loop in this launch");
        }
        overrides.reset(key);
        try {
            reload.swap("config reset " + key);
        } catch (IOException | RuntimeException failed) {
            return refused(key + " reset, but the reload could not be asked for (" + failed.getClass().getName()
                    + "): it applies at the next reload");
        }
        return PanelAction.ActionResult.of(key + " reset" + RELOADS);
    }

    /** A result the page shows as an error: nothing was changed, or not all. */
    private static PanelAction.ActionResult refused(String line) {
        return new PanelAction.ActionResult(line, null, null, true, null);
    }

    private static String count(int count, String noun) {
        return count + " " + noun + (count == 1 ? "" : "s");
    }

    /**
     * What the key audit of the boot found, as the report tells it.
     *
     * @param unused  the keys a {@code VIDOCQ-CFG-003} anomaly names
     * @param audited the namespaces the audit covers, such as {@code vidocq.http.*}, or a key alone
     */
    record Audit(Set<String> unused, List<String> audited) {

        static Audit of(StartupReportView view) {
            Set<String> unused = new HashSet<>();
            for (ReportAnomaly anomaly : view.anomalies()) {
                String message = anomaly.message();
                int start = message.indexOf(QUOTE_START);
                int end = start < 0 ? -1 : message.indexOf(QUOTE_END, start + QUOTE_START.length());
                if (UNREAD_KEY.equals(anomaly.code()) && end >= 0) {
                    unused.add(message.substring(start + QUOTE_START.length(), end));
                }
            }
            List<String> audited = new ArrayList<>();
            for (ReportSection section : view.sections()) {
                if (!"configuration".equals(section.id())) {
                    continue;
                }
                for (ReportLine line : section.lines()) {
                    if ("audited".equals(line.key())) {
                        audited.addAll(line.values());
                    }
                }
            }
            return new Audit(Set.copyOf(unused), List.copyOf(audited));
        }

        String status(String key) {
            if (unused.contains(key)) {
                return UNUSED;
            }
            for (String namespace : audited) {
                boolean claimed = namespace.endsWith("*")
                        ? key.startsWith(namespace.substring(0, namespace.length() - 1))
                        : key.equals(namespace);
                if (claimed) {
                    return CLAIMED;
                }
            }
            return NOT_AUDITED;
        }
    }
}

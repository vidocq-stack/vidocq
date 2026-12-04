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
package io.vidocq.runtime.extensions.essentials.chappe;

import io.vidocq.chappe.api.Handler;
import io.vidocq.chappe.api.WebSocketHandler;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountConfig;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountHandlerProvider;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.VidocqExtension;
import io.vidocq.runtime.spi.config.VidocqConfig;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeMap;

/**
 * Read the config {@code vidocq.http.mount.<name>.*} and save each mount
 * declared on the {@link ChappeMountPoint} via the {@link MountHandlerProvider}
 * denoted by {@code vidocq.http.mount.<name>.type}.
 *
 * <p>Priority 7000 — after programmatic contributing extensions
 * (Cassini: 500, custom apps: generally < 5000) and older than
 * {@code ChappeServerBootstrap} (10,000) which starts the servers.</p>
 *
 * <h3>Configuration format</h3>
 * <pre>{@code
 * vidocq.http.mount.ui.path = /
 * vidocq.http.mount.ui.type = static
 * vidocq.http.mount.ui.classpath = static
 * vidocq.http.mount.ui.cache-in-memory = true
 *
 * vidocq.http.mount.api.path = /api
 * vidocq.http.mount.api.type = restful # standard Jakarta REST
 *
 * vidocq.http.mount.legacy.path = /srv
 * vidocq.http.mount.legacy.type = servlet # standard Jakarta Servlet
 * vidocq.http.mount.legacy.priority = 200 # optional overload
 * vidocq.http.mount.legacy.listener = secured # default: "default"
 *
 * vidocq.http.mount.roomws.path = /ws/rooms/{pin} # WebSocket pattern (RFC 6455)
 * vidocq.http.mount.roomws.type = websocket # built-in; .handler is a WebSocketHandler CDI bean
 * vidocq.http.mount.roomws.handler = com.example.RoomSocket
 * }</pre>
 *
 * <p>The values ​​​​of {@code .type} describe the <b>standard contract</b>
 * (e.g. {@code restful}, {@code servlet}, {@code static}), not one
 * implementation. This leaves the door open for several providers to
 * the same type; a future {@code .impl} will then be able to discriminate.</p>
 *
 * <p>Mounts are routed in <b>descending priority</b>, together with the
 * mounts other extensions make in code (whose priority is the length of
 * their prefix): one mount with a higher priority wins against another
 * that shares a shorter prefix. Two mounts on the same prefix of one
 * listener fail at startup. The <b>default priority</b> is the length of the
 * normalized prefix, which naturally ensures that {@code /api} wins
 * against {@code /} without having to specify it.</p>
 */
public final class ChappeMountConfigExtension implements VidocqExtension {

    private static final System.Logger LOG = System.getLogger(ChappeMountConfigExtension.class.getName());

    private static final String PREFIX = "vidocq.http.mount.";
    private static final String SUFFIX_PATH = ".path";
    private static final String MOUNT = "Mount '";

    /**
     * Built-in mount type handled here (not via a {@link MountHandlerProvider}, since a WebSocket
     * is registered with {@code router.webSocket(pattern, handler)} rather than mounted as an HTTP
     * {@link Handler}). The handler is a CDI bean named by {@code .handler}, resolved from Vauban.
     */
    private static final String TYPE_WEBSOCKET = "websocket";

    @Override
    public String name() {
        return "chappe-mount-config";
    }

    @Override
    public int priority() {
        return 7_000;
    }

    @Override
    public void onStart(ExtensionContext context) {
        VidocqConfig config = context.config();
        Set<String> mountNames = collectMountNames(config);
        if (mountNames.isEmpty()) {
            return;
        }

        Map<String, MountHandlerProvider> providers = loadProviders();
        List<MountConfig> mounts = new ArrayList<>();
        Map<String, MountKeys> keysByMount = new HashMap<>();

        for (String name : mountNames) {
            MountKeys keys = new MountKeys(config);
            keysByMount.put(name, keys);
            String prefix = keys.getValue(PREFIX + name + SUFFIX_PATH, String.class, "/");
            String listener = keys.getValue(PREFIX + name + ".listener", String.class, ChappeListener.DEFAULT);
            String normalizedPrefix = normalizePrefix(prefix);
            int priority = keys.getValue(PREFIX + name + ".priority", Integer.class,
                    defaultPriority(normalizedPrefix));
            mounts.add(new MountConfig(name, normalizedPrefix, listener, priority, keys, context));
        }
        mounts.sort(Comparator.comparingInt(MountConfig::priority).reversed());

        for (MountConfig m : mounts) {
            String type = m.property("type")
                    .orElseThrow(() -> new IllegalStateException(
                            MOUNT + m.name() + "' is missing required " + PREFIX + m.name() + ".type"));
            if (TYPE_WEBSOCKET.equals(type)) {
                mountWebSocket(m);
                warnUnread(m.name(), type, keysByMount.get(m.name()));
                continue;
            }
            MountHandlerProvider provider = providers.get(type);
            if (provider == null) {
                throw new IllegalStateException(
                        "No MountHandlerProvider registered for type='" + type
                                + "' (mount '" + m.name() + "'). "
                                + "Available types: " + providers.keySet());
            }
            Handler handler = provider.create(m);
            // strip-prefix=false → routing-only mount: the handler sees the full path, so resources
            // with absolute @Path (e.g. MicroProfile Health @Path("/health")) match at the prefix
            // without the path doubling, while sibling prefixes (static /, /api) stay routable.
            boolean stripPrefix = m.property("strip-prefix", Boolean.class, provider.stripPrefix());
            int order = m.property("order", Integer.class, provider.order());
            ChappeMountPoint.instance().mount(m.listener(), m.prefix(), handler, stripPrefix, m.priority(),
                    PREFIX + m.name(), order);
            LOG.log(System.Logger.Level.INFO,
                    "Mounted ''{0}'' (type={1}) on listener={2} prefix={3} priority={4} strip-prefix={5} order={6}",
                    m.name(), type, m.listener(), m.prefix().isEmpty() ? "/" : m.prefix(),
                    m.priority(), stripPrefix, order);
            warnUnread(m.name(), type, keysByMount.get(m.name()));
        }
    }

    /**
     * Names at WARNING the keys of a mount nobody read, as the runtime names those of a misspelled prefix. Not a
     * failure: the provider of the type may come from another project and read a key when it serves.
     */
    private static void warnUnread(String mount, String type, MountKeys keys) {
        for (String key : keys.unread(PREFIX + mount + ".")) {
            LOG.log(System.Logger.Level.WARNING, "Configuration key '" + key + "' is read by nothing and has no"
                    + " effect: the mount '" + mount + "' (type=" + type + ") does not know it");
        }
    }

    /**
     * Registers a declarative {@code type=websocket} mount: resolves the {@link WebSocketHandler}
     * CDI bean named by {@code .handler} from the Vauban container and binds it to the {@code .path}
     * pattern (e.g. {@code /ws/rooms/{pin}}) on the mount's listener via {@code router.webSocket()}.
     */
    private static void mountWebSocket(MountConfig m) {
        String pattern = m.prefix();
        String handlerClass = m.property("handler")
                .orElseThrow(() -> new IllegalStateException(
                        MOUNT + m.name() + "' (type=websocket) requires " + PREFIX + m.name()
                                + ".handler=<fully-qualified WebSocketHandler bean>"));
        var container = m.extensionContext().container();
        Class<?> beanClass;
        try {
            beanClass = Class.forName(handlerClass, false, container.classLoader());
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(MOUNT + m.name()
                    + "': WebSocket handler class not found: " + handlerClass, e);
        }
        Object bean = container.select(beanClass);
        if (!(bean instanceof WebSocketHandler ws)) {
            throw new IllegalStateException(MOUNT + m.name() + "': " + handlerClass
                    + " must implement " + WebSocketHandler.class.getName());
        }
        ChappeMountPoint.instance().webSocket(m.listener(), pattern, ws);
        LOG.log(System.Logger.Level.INFO,
                "Mounted ''{0}'' (type=websocket) on listener={1} pattern={2} handler={3}",
                m.name(), m.listener(), pattern, handlerClass);
    }

    private static Set<String> collectMountNames(VidocqConfig config) {
        // The first segment after the prefix names the mount, and its .path key declares it.
        Map<String, List<String>> keysByName = new TreeMap<>();
        for (String key : config.getPropertyNames()) {
            int dot = key.startsWith(PREFIX) ? key.indexOf('.', PREFIX.length()) : -1;
            if (dot > PREFIX.length()) {
                keysByName.computeIfAbsent(key.substring(PREFIX.length(), dot), _ -> new ArrayList<>()).add(key);
            }
        }
        Set<String> names = new LinkedHashSet<>();
        for (Map.Entry<String, List<String>> entry : keysByName.entrySet()) {
            String name = entry.getKey();
            List<String> keys = entry.getValue();
            if (!keys.contains(PREFIX + name + SUFFIX_PATH)) {
                throw undeclaredMount(name, keys);
            }
            names.add(name);
        }
        return names;
    }

    /**
     * Keys of a mount without its {@code .path} used to be ignored without a word: a mount written with a
     * guessed key served nothing, and a {@code restful} one still turned the automatic REST mount off.
     */
    private static IllegalStateException undeclaredMount(String name, List<String> keys) {
        List<String> sorted = keys.stream().sorted().toList();
        return new IllegalStateException(MOUNT + name + "' has no " + PREFIX + name + SUFFIX_PATH
                + ", the key that declares a mount, so " + String.join(", ", sorted) + " would be ignored. Add "
                + PREFIX + name + SUFFIX_PATH + " (/ for the root). A mount name has no dot.");
    }

    private static String normalizePrefix(String raw) {
        if (raw == null || raw.isEmpty() || "/".equals(raw)) return "";
        return raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
    }

    /**
     * Default priority derived from prefix length: one mount on one
     * Longer prefix should win against a root catch-all. The mount {@code "/"}
     * (normalized prefix {@code ""}) therefore has priority 0; {@code "/api"} takes precedence
     * 4; {@code "/api/v2"} has priority 7. User can override via
     * {@code vidocq.http.mount.<n>.priority=<int>}.
     */
    private static int defaultPriority(String normalizedPrefix) {
        return normalizedPrefix.length();
    }

    private static Map<String, MountHandlerProvider> loadProviders() {
        Map<String, MountHandlerProvider> map = new HashMap<>();
        for (MountHandlerProvider p : ServiceLoader.load(MountHandlerProvider.class)) {
            MountHandlerProvider previous = map.putIfAbsent(p.type(), p);
            if (previous != null) {
                throw new IllegalStateException(
                        "Two MountHandlerProvider register the same type='" + p.type()
                                + "': " + previous.getClass().getName() + " and " + p.getClass().getName());
            }
        }
        return map;
    }
}

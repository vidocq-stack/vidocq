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

import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.settings.MountSettings;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountConfig;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountHandlerProvider;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.VidocqExtension;
import io.vidocq.runtime.spi.config.VidocqConfig;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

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
    private static final String MOUNT = "Mount '";

    /**
     * Built-in mount type handled here (not via a {@link MountHandlerProvider}, since a WebSocket
     * is registered with {@code router.add(WebSocketRoutes.webSocket(pattern, handler))} rather than mounted as an HTTP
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
        // Chappe reads the declarations: which mounts there are, where and in which order.
        List<MountSettings> declared = MountSettings.read(VidocqChappeSettings.of(config));
        if (declared.isEmpty()) {
            return;
        }

        Map<String, MountHandlerProvider> providers = loadProviders();
        List<MountConfig> mounts = new ArrayList<>();
        Map<String, MountKeys> keysByMount = new HashMap<>();
        Map<String, MountSettings> settingsByMount = new HashMap<>();

        for (MountSettings declaration : declared) {
            MountKeys keys = new MountKeys(config);
            keysByMount.put(declaration.name(), keys);
            // The mount as Chappe reads it, through the configuration that remembers the keys it was asked for.
            MountSettings mount = MountSettings.of(VidocqChappeSettings.of(keys), declaration.name());
            settingsByMount.put(mount.name(), mount);
            mounts.add(new MountConfig(mount.name(), mount.path(), mount.listener(), mount.priority(), keys, context));
        }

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
            // true or false, as the other flags of a mount: another word stops the start, naming the key.
            boolean stripPrefix = settingsByMount.get(m.name()).flag("strip-prefix", provider.stripPrefix());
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
        var container = m.extensionContext().engine(VaubanContainer.class).orElseThrow();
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

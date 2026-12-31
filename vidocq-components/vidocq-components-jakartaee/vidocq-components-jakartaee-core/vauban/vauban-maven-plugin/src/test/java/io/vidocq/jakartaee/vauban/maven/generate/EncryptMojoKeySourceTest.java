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
package io.vidocq.jakartaee.vauban.maven.generate;

import io.vidocq.jakartaee.vauban.sjar.SjarArchiveReader;
import io.vidocq.jakartaee.vauban.sjar.SjarKeyProvider;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.DebugConfigurationListener;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.logging.Log;
import org.apache.maven.project.MavenProject;
import org.apache.maven.settings.Proxy;
import org.apache.maven.settings.Server;
import org.apache.maven.settings.Settings;
import org.apache.maven.settings.building.SettingsProblem;
import org.apache.maven.settings.crypto.SettingsDecrypter;
import org.apache.maven.settings.crypto.SettingsDecryptionResult;
import org.codehaus.plexus.component.configurator.converters.composite.ObjectWithFieldsConverter;
import org.codehaus.plexus.component.configurator.converters.lookup.DefaultConverterLookup;
import org.codehaus.plexus.component.configurator.expression.ExpressionEvaluator;
import org.codehaus.plexus.configuration.xml.XmlPlexusConfiguration;
import org.codehaus.plexus.logging.AbstractLogger;
import org.codehaus.plexus.logging.Logger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.spec.SecretKeySpec;
import java.io.File;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ModuleDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Where {@code vauban:encrypt} reads its key from, and that the key never reaches a log. Deprecated API on
 * purpose: {@link DebugConfigurationListener} is what Maven 3 prints the configuration with under {@code -X}, and
 * the {@link MavenSession} constructor the only light way to build one.
 */
@SuppressWarnings("deprecation")
class EncryptMojoKeySourceTest {

    private static final String KEY = "a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8a9b0c1d2e3f4a5b6c7d8e9f0a1b2";
    private static final String OTHER_KEY = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff";

    @TempDir
    Path tmp;

    private final RecordingLog log = new RecordingLog();
    private final MavenProject project = new MavenProject();
    private final Properties userProperties = new Properties();
    private final Settings settings = new Settings();
    private Path jar;

    @Test
    @DisplayName("the key comes from the environment variable VAUBAN_SJAR_KEY, with no warning")
    void keyFromEnvironment() throws Exception {
        var mojo = mojo();
        mojo.environment = Map.of(SjarKeyProvider.ENV_KEY, KEY)::get;

        mojo.execute();

        assertEncryptedWith(KEY);
        assertTrue(log.warnings().isEmpty(), log.warnings().toString());
        assertTrue(log.contains("the environment variable VAUBAN_SJAR_KEY"), log.all().toString());
        assertKeyNeverLogged();
    }

    @Test
    @DisplayName("the key comes from a file named by sjarKeyFile, ahead of the environment variable")
    void keyFromFile() throws Exception {
        var keyFile = tmp.resolve("sjar.key");
        Files.writeString(keyFile, KEY + "\n");
        var mojo = mojo();
        set(mojo, "sjarKeyFile", keyFile.toFile());
        mojo.environment = Map.of(SjarKeyProvider.ENV_KEY, OTHER_KEY)::get;

        mojo.execute();

        assertEncryptedWith(KEY);
        assertTrue(log.warnings().isEmpty(), log.warnings().toString());
        assertKeyNeverLogged();
    }

    @Test
    @DisplayName("a key file that does not exist fails the build and names the file, not a key")
    void missingKeyFile() throws Exception {
        var mojo = mojo();
        set(mojo, "sjarKeyFile", tmp.resolve("absent.key").toFile());

        var e = assertThrows(MojoExecutionException.class, mojo::execute);

        assertTrue(e.getMessage().contains("absent.key"), e.getMessage());
    }

    @Test
    @DisplayName("the key comes from the password of a server of settings.xml, decrypted by Maven")
    void keyFromSettingsServer() throws Exception {
        var server = new Server();
        server.setId("vauban-sjar");
        server.setPassword("{encrypted}");
        settings.addServer(server);
        var mojo = mojo();
        set(mojo, "sjarKeyServerId", "vauban-sjar");
        set(mojo, "settingsDecrypter", decrypterTurning("{encrypted}", KEY));

        mojo.execute();

        assertEncryptedWith(KEY);
        assertTrue(log.warnings().isEmpty(), log.warnings().toString());
        assertTrue(log.contains("vauban-sjar"), log.all().toString());
        assertKeyNeverLogged();
    }

    @Test
    @DisplayName("a server id absent from settings.xml fails the build")
    void unknownSettingsServer() throws Exception {
        var mojo = mojo();
        set(mojo, "sjarKeyServerId", "nowhere");

        var e = assertThrows(MojoExecutionException.class, mojo::execute);

        assertTrue(e.getMessage().contains("nowhere"), e.getMessage());
    }

    @Test
    @DisplayName("-Dvauban.sjar.key still works, with a warning that names the safe sources and never the key")
    void keyFromUserPropertyWarns() throws Exception {
        userProperties.setProperty("vauban.sjar.key", KEY);
        var mojo = mojo();

        mojo.execute();

        assertEncryptedWith(KEY);
        assertSafeSourcesWarning();
        assertKeyNeverLogged();
    }

    @Test
    @DisplayName("the property vauban.sjar.key of the POM still works, with the same warning")
    void keyFromProjectPropertyWarns() throws Exception {
        project.getProperties().setProperty("vauban.sjar.key", KEY);
        var mojo = mojo();

        mojo.execute();

        assertEncryptedWith(KEY);
        assertSafeSourcesWarning();
        assertKeyNeverLogged();
    }

    @Test
    @DisplayName("<sjarKey> still works, ahead of the other sources, with the same warning")
    void keyFromParameterWarns() throws Exception {
        var mojo = mojo();
        set(mojo, "sjarKey", new EncryptMojo.HiddenKey(KEY));
        mojo.environment = Map.of(SjarKeyProvider.ENV_KEY, OTHER_KEY)::get;

        mojo.execute();

        assertEncryptedWith(KEY);
        assertSafeSourcesWarning();
        assertKeyNeverLogged();
    }

    @Test
    @DisplayName("without any key the build fails and names the safe sources first")
    void noKey() throws Exception {
        var mojo = mojo();

        var e = assertThrows(MojoExecutionException.class, mojo::execute);

        var message = e.getMessage();
        assertTrue(message.contains(SjarKeyProvider.ENV_KEY), message);
        assertTrue(message.contains("sjarKeyFile"), message);
        assertTrue(message.contains("sjarKeyServerId"), message);
        assertFalse(message.contains("-Dvauban.sjar.key="), message);
        assertFalse(message.contains("<sjarKey>"), message);
    }

    @Test
    @DisplayName("a key that is not hexadecimal fails the build without quoting any of it")
    void invalidKeyIsNotQuoted() throws Exception {
        var secret = "zz" + KEY.substring(2);
        var mojo = mojo();
        mojo.environment = Map.of(SjarKeyProvider.ENV_KEY, secret)::get;

        var e = assertThrows(MojoExecutionException.class, mojo::execute);

        for (Throwable t = e; t != null; t = t.getCause()) {
            var message = String.valueOf(t.getMessage());
            assertFalse(message.contains("zz"), message);
            assertFalse(message.contains(KEY.substring(2, 12)), message);
        }
    }

    @Test
    @DisplayName("the configuration Maven prints with -X shows no key given as <sjarKey>")
    void debugDumpHidesTheKey() throws Exception {
        var mojo = new EncryptMojo();
        var configuration = new XmlPlexusConfiguration("configuration");
        configuration.addChild("sjarKey", KEY);
        configuration.addChild("keyAlias", "my-key");
        var debug = new RecordingLogger();

        new ObjectWithFieldsConverter().processConfiguration(new DefaultConverterLookup(), mojo,
                getClass().getClassLoader(), configuration, new LiteralEvaluator(),
                new DebugConfigurationListener(debug));

        assertTrue(debug.lines.stream().anyMatch(line -> line.contains("sjarKey")), debug.lines.toString());
        assertTrue(debug.lines.stream().anyMatch(line -> line.contains("my-key")), debug.lines.toString());
        assertTrue(debug.lines.stream().noneMatch(line -> line.contains(KEY)), debug.lines.toString());
        var configured = get(mojo, "sjarKey");
        assertEquals(KEY, ((EncryptMojo.HiddenKey) configured).value());
        assertFalse(configured.toString().contains(KEY));
    }

    @Test
    @DisplayName("<sjarKey> set to a property that is not defined leaves the key to the other sources")
    void undefinedSjarKeyExpression() throws Exception {
        var mojo = mojo();
        var configuration = new XmlPlexusConfiguration("configuration");
        configuration.addChild("sjarKey", "${not.defined}");
        var debug = new RecordingLogger();

        new ObjectWithFieldsConverter().processConfiguration(new DefaultConverterLookup(), mojo,
                getClass().getClassLoader(), configuration, new UndefinedEvaluator(),
                new DebugConfigurationListener(debug));
        mojo.environment = Map.of(SjarKeyProvider.ENV_KEY, KEY)::get;
        mojo.execute();

        assertEncryptedWith(KEY);
        assertTrue(log.warnings().isEmpty(), log.warnings().toString());
    }

    // ---- helpers ------------------------------------------------------------------------------

    private void assertSafeSourcesWarning() {
        var warnings = log.warnings();
        assertEquals(1, warnings.size(), warnings.toString());
        var warning = warnings.getFirst();
        assertTrue(warning.contains(SjarKeyProvider.ENV_KEY), warning);
        assertTrue(warning.contains("sjarKeyFile"), warning);
        assertTrue(warning.contains("sjarKeyServerId"), warning);
    }

    private void assertKeyNeverLogged() {
        for (var line : log.all()) {
            assertFalse(line.contains(KEY), line);
            assertFalse(line.contains(KEY.substring(0, 16)), line);
        }
    }

    private void assertEncryptedWith(String hex) throws IOException {
        var key = new SecretKeySpec(HexFormat.of().parseHex(hex), "AES");
        try (var reader = new SjarArchiveReader(jar, SjarKeyProvider.withKey(key))) {
            assertTrue(reader.classEntries().stream().anyMatch(e -> e.contains("Impl")),
                    reader.classEntries().toString());
        }
    }

    private EncryptMojo mojo() throws Exception {
        jar = modularJar();
        var artifact = new DefaultArtifact("com.acme", "lib", "1", null, "jar", null, new DefaultArtifactHandler("jar"));
        artifact.setFile(jar.toFile());
        project.setArtifact(artifact);
        var request = new DefaultMavenExecutionRequest();
        request.setUserProperties(userProperties);
        request.setSystemProperties(new Properties());
        var mojo = new EncryptMojo();
        mojo.setLog(log);
        mojo.environment = _ -> null;
        set(mojo, "project", project);
        set(mojo, "session", new MavenSession(null, null, request, null));
        set(mojo, "settings", settings);
        set(mojo, "keyAlias", "default");
        return mojo;
    }

    private Path modularJar() throws IOException {
        var path = tmp.resolve("lib-1.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(path))) {
            out.putNextEntry(new JarEntry("module-info.class"));
            out.write(ClassFile.of().buildModule(ModuleAttribute.of(ModuleDesc.of("com.acme.lib"),
                    module -> module.requires(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null)
                            .exports(java.lang.constant.PackageDesc.of("com.acme.lib"), 0))));
            out.closeEntry();
            out.putNextEntry(new JarEntry("com/acme/lib/internal/Impl.class"));
            out.write(ClassFile.of().build(ClassDesc.of("com.acme.lib.internal.Impl"), _ -> { }));
            out.closeEntry();
        }
        return path;
    }

    private static SettingsDecrypter decrypterTurning(String encrypted, String clear) {
        return request -> {
            var servers = new ArrayList<Server>();
            for (var server : request.getServers()) {
                var copy = server.clone();
                if (encrypted.equals(copy.getPassword())) {
                    copy.setPassword(clear);
                }
                servers.add(copy);
            }
            return new SettingsDecryptionResult() {
                @Override public Server getServer() { return servers.isEmpty() ? null : servers.getFirst(); }
                @Override public List<Server> getServers() { return servers; }
                @Override public Proxy getProxy() { return null; }
                @Override public List<Proxy> getProxies() { return List.of(); }
                @Override public List<SettingsProblem> getProblems() { return List.of(); }
            };
        };
    }

    private static void set(EncryptMojo mojo, String name, Object value) throws ReflectiveOperationException {
        var field = EncryptMojo.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(mojo, value);
    }

    private static Object get(EncryptMojo mojo, String name) throws ReflectiveOperationException {
        var field = EncryptMojo.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(mojo);
    }

    /** Evaluates every value as itself, as Maven does for a value with no expression. */
    private static final class LiteralEvaluator implements ExpressionEvaluator {
        @Override public Object evaluate(String expression) { return expression; }
        @Override public File alignToBaseDirectory(File file) { return file; }
    }

    /** Evaluates every expression to nothing, as Maven does for a property no one defines. */
    private static final class UndefinedEvaluator implements ExpressionEvaluator {
        @Override public Object evaluate(String expression) { return expression.startsWith("${") ? null : expression; }
        @Override public File alignToBaseDirectory(File file) { return file; }
    }

    /** The Plexus logger Maven gives {@link DebugConfigurationListener} under -X. */
    private static final class RecordingLogger extends AbstractLogger {
        final List<String> lines = new ArrayList<>();

        RecordingLogger() { super(Logger.LEVEL_DEBUG, "test"); }

        @Override public void debug(String message, Throwable t) { lines.add(message); }
        @Override public void info(String message, Throwable t) { lines.add(message); }
        @Override public void warn(String message, Throwable t) { lines.add(message); }
        @Override public void error(String message, Throwable t) { lines.add(message); }
        @Override public void fatalError(String message, Throwable t) { lines.add(message); }
        @Override public Logger getChildLogger(String name) { return this; }
    }

    /** Keeps every line the mojo logs, with its level. */
    private static final class RecordingLog implements Log {
        private final List<String> lines = new ArrayList<>();

        List<String> all() { return lines; }

        List<String> warnings() {
            return lines.stream().filter(l -> l.startsWith("WARN ")).toList();
        }

        boolean contains(String text) { return lines.stream().anyMatch(l -> l.contains(text)); }

        private void add(String level, CharSequence content, Throwable error) {
            lines.add(level + " " + content + (error == null ? "" : " " + error));
        }

        @Override public boolean isDebugEnabled() { return true; }
        @Override public void debug(CharSequence content) { add("DEBUG", content, null); }
        @Override public void debug(CharSequence content, Throwable error) { add("DEBUG", content, error); }
        @Override public void debug(Throwable error) { add("DEBUG", "", error); }
        @Override public boolean isInfoEnabled() { return true; }
        @Override public void info(CharSequence content) { add("INFO", content, null); }
        @Override public void info(CharSequence content, Throwable error) { add("INFO", content, error); }
        @Override public void info(Throwable error) { add("INFO", "", error); }
        @Override public boolean isWarnEnabled() { return true; }
        @Override public void warn(CharSequence content) { add("WARN", content, null); }
        @Override public void warn(CharSequence content, Throwable error) { add("WARN", content, error); }
        @Override public void warn(Throwable error) { add("WARN", "", error); }
        @Override public boolean isErrorEnabled() { return true; }
        @Override public void error(CharSequence content) { add("ERROR", content, null); }
        @Override public void error(CharSequence content, Throwable error) { add("ERROR", content, error); }
        @Override public void error(Throwable error) { add("ERROR", "", error); }
    }
}

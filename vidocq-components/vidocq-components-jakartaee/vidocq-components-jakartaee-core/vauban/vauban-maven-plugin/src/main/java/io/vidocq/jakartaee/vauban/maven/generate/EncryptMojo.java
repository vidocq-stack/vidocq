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

import io.vidocq.jakartaee.vauban.sjar.SjarEncryptor;
import io.vidocq.jakartaee.vauban.sjar.SjarKeyProvider;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Component;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;
import org.apache.maven.settings.Settings;
import org.apache.maven.settings.crypto.DefaultSettingsDecryptionRequest;
import org.apache.maven.settings.crypto.SettingsDecrypter;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HexFormat;
import java.util.function.UnaryOperator;

/**
 * Maven goal that encrypts internal classes of a modular JAR in-place.
 * Classes in {@code exports} and {@code opens} packages stay in clear text;
 * all other classes are encrypted with AES-256-GCM.
 *
 * <p>The result is a standard JAR that:
 * <ul>
 *   <li>Can be compiled against (exported types visible)</li>
 *   <li>Can be distributed via Maven (single artifact)</li>
 *   <li>Has internal implementation classes protected</li>
 * </ul>
 *
 * <p>Requires a modular JAR (with {@code module-info.class}).
 *
 * <p>Key resolution, the first source that gives a key wins:
 * <ol>
 *   <li>{@code <sjarKey>}, then the property {@code vauban.sjar.key} ({@code -D} or the POM): kept for
 *       compatibility, discouraged. A {@code -D} value is in the arguments of the {@code mvn} process, which
 *       any local user can list, so the goal warns when it uses either.</li>
 *   <li>{@code <sjarKeyFile>} ({@code -Dvauban.sjar.keyFile}): a file that holds the key.</li>
 *   <li>{@code <sjarKeyServerId>} ({@code -Dvauban.sjar.keyServerId}): the password of that server in
 *       {@code settings.xml}, decrypted by Maven when it is encrypted.</li>
 *   <li>The environment variable {@code VAUBAN_SJAR_KEY}.</li>
 * </ol>
 * Every source holds the key as 64 hexadecimal digits. The goal never logs the key, and Maven's {@code -X}
 * configuration dump shows {@code <sjarKey>} as {@link HiddenKey#toString() hidden}.
 */
@Mojo(name = "encrypt",
      defaultPhase = LifecyclePhase.PACKAGE,
      threadSafe = true)
public class EncryptMojo extends AbstractMojo {

    /** The property that once was the documented way to pass the key. */
    static final String KEY_PROPERTY = "vauban.sjar.key";

    /** A parameter and a requirement of the hand-written descriptor: {@code @Component} says the second. */
    @SuppressWarnings("java:S1874") // deprecated for @Inject, whose runtime retention could change the injection
    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    @Component
    private MavenProject project;

    /** Read for {@value #KEY_PROPERTY} here, not bound to a field, so that Maven's -X dump never prints it. */
    @Parameter(defaultValue = "${session}", readonly = true, required = true)
    private MavenSession session;

    @Parameter(defaultValue = "${settings}", readonly = true, required = true)
    private Settings settings;

    /**
     * Decrypts the password of {@code <sjarKeyServerId>}. Injected by the {@code requirement} the hand-written
     * {@code META-INF/maven/plugin.xml} declares for this goal (no descriptor is generated from annotations);
     * {@code @Component} has class retention and says the same, for the descriptor's check.
     */
    @SuppressWarnings("java:S1874") // deprecated for @Inject, whose runtime retention could change the injection
    @Component
    private SettingsDecrypter settingsDecrypter;

    @Parameter(property = "vauban.sjar.keyAlias", defaultValue = "default")
    private String keyAlias;

    /** Discouraged: the key itself. Not bound to {@value #KEY_PROPERTY}, which {@link #resolveKey} reads. */
    @Parameter
    private HiddenKey sjarKey;

    @Parameter(property = "vauban.sjar.keyFile")
    private File sjarKeyFile;

    @Parameter(property = "vauban.sjar.keyServerId")
    private String sjarKeyServerId;

    @Parameter(property = "vauban.sjar.skip", defaultValue = "false")
    private boolean skip;

    /** The environment, replaced by the tests. */
    UnaryOperator<String> environment = System::getenv;

    @Override
    public void execute() throws MojoExecutionException {
        if (skip) {
            getLog().info("Vauban: encryption skipped");
            return;
        }

        var artifact = project.getArtifact();
        if (artifact == null || artifact.getFile() == null) {
            throw new MojoExecutionException(
                    "No project artifact found. The encrypt goal must run after the package phase.");
        }

        var jarPath = artifact.getFile().toPath();
        if (!jarPath.toString().endsWith(".jar")) {
            getLog().warn("Vauban: artifact is not a JAR, skipping: " + jarPath);
            return;
        }

        try {
            var key = resolveKey();
            getLog().info("Vauban: encrypting internal classes in " + jarPath.getFileName());
            SjarEncryptor.encryptJar(jarPath, key, keyAlias);
            getLog().info("Vauban: JAR encrypted in-place (key alias: " + keyAlias + ")");

        } catch (IllegalArgumentException e) {
            throw new MojoExecutionException(e.getMessage(), e);
        } catch (MojoExecutionException e) {
            throw e;
        } catch (Exception e) {
            throw new MojoExecutionException("Encryption failed", e);
        }
    }

    private SecretKey resolveKey() throws MojoExecutionException {
        if (sjarKey != null && !isBlank(sjarKey.value())) {
            warnUnsafe("the <sjarKey> parameter");
            return parseHexKey(sjarKey.value(), "<sjarKey>");
        }
        var property = keyProperty();
        if (!isBlank(property)) {
            warnUnsafe("the property " + KEY_PROPERTY);
            return parseHexKey(property, "the property " + KEY_PROPERTY);
        }
        if (sjarKeyFile != null) {
            return parseHexKey(readKeyFile(), "the key file " + sjarKeyFile);
        }
        if (!isBlank(sjarKeyServerId)) {
            return parseHexKey(serverPassword(), "the server '" + sjarKeyServerId + "' of settings.xml");
        }
        var envKey = environment.apply(SjarKeyProvider.ENV_KEY);
        if (!isBlank(envKey)) {
            return parseHexKey(envKey, "the environment variable " + SjarKeyProvider.ENV_KEY);
        }
        throw new MojoExecutionException("No encryption key found. Set the " + SjarKeyProvider.ENV_KEY
                + " environment variable, <sjarKeyFile> (-Dvauban.sjar.keyFile=<file>) or <sjarKeyServerId>"
                + " (-Dvauban.sjar.keyServerId=<id>, the password of that server in settings.xml): "
                + "64 hexadecimal digits.");
    }

    /** {@value #KEY_PROPERTY} as Maven resolves a property: the command line first, then the POM. */
    private String keyProperty() {
        if (session != null) {
            var user = session.getUserProperties().getProperty(KEY_PROPERTY);
            if (user != null) {
                return user;
            }
            var system = session.getSystemProperties().getProperty(KEY_PROPERTY);
            if (system != null) {
                return system;
            }
        }
        return project.getProperties().getProperty(KEY_PROPERTY);
    }

    private void warnUnsafe(String source) {
        getLog().warn("Vauban: the sjar key comes from " + source + ". A key passed with -D is in the arguments"
                + " of the mvn process, which any user of the machine can list, and a key in the POM is in its"
                + " history. Use the " + SjarKeyProvider.ENV_KEY + " environment variable, <sjarKeyFile>"
                + " (-Dvauban.sjar.keyFile) or <sjarKeyServerId> (-Dvauban.sjar.keyServerId, a server of"
                + " settings.xml) instead.");
    }

    private String readKeyFile() throws MojoExecutionException {
        try {
            return Files.readString(sjarKeyFile.toPath(), StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new MojoExecutionException("Cannot read the sjar key file " + sjarKeyFile + ": " + e, e);
        }
    }

    private String serverPassword() throws MojoExecutionException {
        var server = settings == null ? null : settings.getServer(sjarKeyServerId);
        if (server == null) {
            throw new MojoExecutionException("No server '" + sjarKeyServerId
                    + "' in settings.xml: <sjarKeyServerId> names the server whose password holds the sjar key.");
        }
        if (settingsDecrypter == null) {
            return server.getPassword();
        }
        var result = settingsDecrypter.decrypt(new DefaultSettingsDecryptionRequest(server));
        if (!result.getProblems().isEmpty()) {
            throw new MojoExecutionException("Cannot decrypt the password of the server '" + sjarKeyServerId
                    + "' of settings.xml: " + result.getProblems().getFirst().getMessage());
        }
        return result.getServer().getPassword();
    }

    /** Parses the key without ever quoting it: an error names the source and the length only. */
    private SecretKey parseHexKey(String text, String source) throws MojoExecutionException {
        if (text == null) {
            throw new MojoExecutionException("No sjar key in " + source + ".");
        }
        var hex = text.strip();
        byte[] bytes;
        try {
            bytes = HexFormat.of().parseHex(hex);
        } catch (IllegalArgumentException _) {
            throw new MojoExecutionException("The sjar key from " + source
                    + " is not hexadecimal: it must be 64 hexadecimal digits.");
        }
        if (bytes.length != 32) {
            throw new MojoExecutionException("The sjar key from " + source
                    + " must be 256-bit (64 hex chars), got " + hex.length() + " chars");
        }
        getLog().info("Vauban: sjar key read from " + source);
        return new SecretKeySpec(bytes, "AES");
    }

    private static boolean isBlank(String text) {
        return text == null || text.isBlank();
    }

    /**
     * The value of {@code <sjarKey>}. Maven builds it through its {@code String} constructor and prints it,
     * under {@code -X}, with {@link #toString()}, which hides it. It must have no {@code set} method: Maven
     * would call it instead, and print the text it passes.
     */
    public static final class HiddenKey {

        private final String value;

        /** Called by Maven when {@code <sjarKey>} names a property that is not defined: no key. */
        public HiddenKey() {
            this(null);
        }

        /**
         * Called by Maven with the configured text.
         *
         * @param value the key, 64 hexadecimal digits
         */
        public HiddenKey(String value) {
            this.value = value;
        }

        String value() {
            return value;
        }

        @Override
        public String toString() {
            return "(hidden)";
        }
    }
}

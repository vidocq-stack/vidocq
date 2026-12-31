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
package io.vidocq.jakartaee.foy.tck;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * The libraries of the TCK's archives (BUG-20261130-13). The TCK resolves {@code slf4j-simple} offline with ShrinkWrap
 * Maven Resolver, which reads the local repository Maven writes and ignores {@code maven.repo.local.tail}: a file
 * Maven found in the tail is absent for it. So the {@code tck-official} profile copies every file of that resolution
 * into the repository Maven writes, at the version the workdir pom asks for. Only the two POMs are read here; the run
 * of the TCK with a part of slf4j in the tail is the proof, in BUG.md.
 */
class TckArchiveLibrariesTest {
    private static final String COPY = "//profile[id='tck-official']//execution[id='copy-tck-archive-libraries']";

    private final XPath xpath = XPathFactory.newInstance().newXPath();

    @Test
    void everyFileOfTheOfflineResolutionGoesIntoTheRepositoryMavenWrites() throws Exception {
        Document pom = parse(moduleDirectory().resolve("pom.xml"));
        String version = "${tck.slf4j.version}";

        List<String> copied = new ArrayList<>();
        NodeList items = (NodeList) xpath.evaluate(COPY + "[goals/goal='copy']//artifactItem", pom,
                XPathConstants.NODESET);
        for (int i = 0; i < items.getLength(); i++) {
            Node item = items.item(i);
            copied.add(text("groupId", item) + ":" + text("artifactId", item) + ":" + text("type", item) + ":"
                    + text("version", item) + " -> " + text("outputDirectory", item));
        }

        assertEquals(List.of(
                copy("slf4j-simple", "jar", version),
                copy("slf4j-simple", "pom", version),
                copy("slf4j-api", "jar", version),
                copy("slf4j-api", "pom", version),
                copy("slf4j-parent", "pom", version),
                copy("slf4j-bom", "pom", version)), copied);
    }

    @Test
    void theCopiedVersionIsTheOneTheWorkdirPomAsksFor() throws Exception {
        Path module = moduleDirectory();

        String copied = xpath.evaluate("/project/properties/tck.slf4j.version", parse(module.resolve("pom.xml")));
        String resolved = xpath.evaluate("/project/dependencies/dependency[artifactId='slf4j-simple']/version",
                parse(module.resolve("src/test/tck-resources/pom.xml")));

        assertEquals(resolved, copied);
    }

    private static String copy(String artifactId, String type, String version) {
        return "org.slf4j:" + artifactId + ":" + type + ":" + version + " -> ${settings.localRepository}/org/slf4j/"
                + artifactId + "/" + version;
    }

    private String text(String element, Node item) throws Exception {
        return xpath.evaluate(element, item);
    }

    private static Document parse(Path pom) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder().parse(pom.toFile());
    }

    private static Path moduleDirectory() throws IOException {
        Path userDirectory = Path.of(System.getProperty("user.dir"));
        for (Path candidate : List.of(userDirectory, userDirectory.resolve("foy-tck"))) {
            if (Files.isRegularFile(candidate.resolve("src/test/tck-resources/pom.xml"))) {
                return candidate;
            }
        }
        throw new IOException("Cannot locate foy-tck from " + userDirectory);
    }
}

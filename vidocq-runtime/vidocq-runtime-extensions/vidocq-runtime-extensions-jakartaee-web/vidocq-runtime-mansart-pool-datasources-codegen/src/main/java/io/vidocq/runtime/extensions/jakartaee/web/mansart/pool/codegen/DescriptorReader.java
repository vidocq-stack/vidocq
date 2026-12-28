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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.codegen;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import javax.annotation.processing.Filer;
import javax.annotation.processing.Messager;
import javax.tools.Diagnostic;
import javax.tools.StandardLocation;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Reads the names of the {@code <data-source>}s of the web descriptors in the output of the compiled module, where the
 * build copied its resources. The names only: the values stay in the descriptor, which the application reads at start.
 * It needs neither Foy nor an API jar, as the processor depends on none.
 */
final class DescriptorReader {

    /** The one Foy reads: the first that exists. */
    private static final List<String> WEB_XML = List.of("WEB-INF/web.xml", "META-INF/web.xml");
    private static final String FRAGMENT = "META-INF/web-fragment.xml";
    private static final String DATA_SOURCE = "data-source";
    private static final String NAME = "name";

    private final Filer filer;
    private final Messager messager;

    DescriptorReader(Filer filer, Messager messager) {
        this.filer = filer;
        this.messager = messager;
    }

    /** The JNDI names, as the descriptors write them. */
    Set<String> dataSources() {
        Set<String> names = new TreeSet<>();
        Optional<Element> webXml = WEB_XML.stream().filter(this::exists).findFirst().flatMap(this::root);
        webXml.ifPresent(root -> names.addAll(names(root)));
        // Foy leaves the fragments of such a descriptor out: no pool would open.
        if (webXml.filter(root -> root.getAttribute("metadata-complete").equals("true")).isEmpty()) {
            root(FRAGMENT).ifPresent(root -> names.addAll(names(root)));
        }
        return names;
    }

    private boolean exists(String file) {
        try (InputStream _ = filer.getResource(StandardLocation.CLASS_OUTPUT, "", file).openInputStream()) {
            return true;
        } catch (IOException _) {
            return false;
        }
    }

    /** The root of a descriptor of the output, empty without the file, or with one that cannot be read. */
    private Optional<Element> root(String file) {
        byte[] content;
        try (InputStream in = filer.getResource(StandardLocation.CLASS_OUTPUT, "", file).openInputStream()) {
            content = in.readAllBytes();
        } catch (IOException _) {
            return Optional.empty();
        }
        try {
            return Optional.of(parser().parse(new ByteArrayInputStream(content)).getDocumentElement());
        } catch (SAXException | IOException | ParserConfigurationException unreadable) {
            // Where, not the message of the parser: it may quote a part of a password.
            messager.printMessage(Diagnostic.Kind.WARNING, file + " cannot be read"
                    + (unreadable instanceof SAXParseException at ? " at line " + at.getLineNumber() : "")
                    + ", and no bean is generated for the <data-source>s it may have");
            return Optional.empty();
        }
    }

    private static List<String> names(Element root) {
        List<String> names = new ArrayList<>();
        for (Element source : children(root, DATA_SOURCE)) {
            children(source, NAME).stream().map(name -> name.getTextContent().strip())
                    .filter(name -> !name.isEmpty()).findFirst().ifPresent(names::add);
        }
        return names;
    }

    /** As Foy reads a descriptor: a DOCTYPE is accepted, and nothing outside the file is read. */
    private static DocumentBuilder parser() throws ParserConfigurationException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newDefaultInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        builder.setErrorHandler(new Thrown());
        return builder;
    }

    /** The child elements of that local name, with or without a prefix: the parser is not namespace aware. */
    private static List<Element> children(Element parent, String localName) {
        List<Element> found = new ArrayList<>();
        for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element
                    && element.getTagName().substring(element.getTagName().indexOf(':') + 1).equals(localName)) {
                found.add(element);
            }
        }
        return found;
    }

    /** The default handler prints a fatal error on the standard error, besides throwing it. */
    private static final class Thrown implements ErrorHandler {
        @Override
        public void warning(SAXParseException exception) {
            // of no effect on the names
        }

        @Override
        public void error(SAXParseException exception) {
            // of a validation, which does not run
        }

        @Override
        public void fatalError(SAXParseException exception) throws SAXException {
            throw exception;
        }
    }
}

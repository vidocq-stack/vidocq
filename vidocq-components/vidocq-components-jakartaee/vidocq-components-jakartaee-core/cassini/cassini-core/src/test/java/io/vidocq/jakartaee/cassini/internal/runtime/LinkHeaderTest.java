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
package io.vidocq.jakartaee.cassini.internal.runtime;

import jakarta.ws.rs.core.Link;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A {@code Link} header writes each parameter as an RFC 8288 quoted-string, its {@code \} and {@code "} escaped, and
 * refuses a name that is no token or a value with a control character: a {@code "} in a title supplied by a client
 * ended the quoted string, and the rest added parameters or link-values of its own (vidocq-security-scans#130, scan
 * finding {@code 20261203-F33}). Read back, the parameters are the ones written.
 */
class LinkHeaderTest {

    private static final String TARGET = "http://e.org/a";

    private static RuntimeDelegate.HeaderDelegate<Link> header;

    @BeforeAll
    static void runtimeDelegate() {
        CassiniRuntimeDelegate delegate = new CassiniRuntimeDelegate();
        RuntimeDelegate.setInstance(delegate);
        header = delegate.createHeaderDelegate(Link.class);
    }

    @Test
    void aQuoteOrABackslashInAValueIsEscaped() {
        Link link = Link.fromUri(TARGET).title("say \"hi\" \\o/").build();

        String expected = "<" + TARGET + ">;title=\"say \\\"hi\\\" \\\\o/\"";
        assertEquals(expected, link.toString());
        assertEquals(expected, header.toString(link));
    }

    @Test
    void aTitleCannotAddParametersOrLinks() {
        String title = "x\"; rel=\"admin\", <http://evil.example/>; rel=\"next";
        Link link = Link.fromUri(TARGET).rel("self").title(title).build();

        Link read = header.fromString(header.toString(link));

        assertEquals(TARGET, read.getUri().toString());
        assertEquals(Map.of("rel", "self", "title", title), read.getParams());
    }

    @Test
    void theLinkBuilderReadsAnEscapedValueBack() {
        Link link = Link.fromUri(TARGET).rel("self").title("x\"; rel=\"admin").build();

        Link read = RuntimeDelegate.getInstance().createLinkBuilder().link(link.toString()).build();

        assertEquals(link.getParams(), read.getParams());
    }

    @Test
    void aSemicolonInAQuotedValueStaysInIt() {
        Link link = Link.fromUri(TARGET).title("a;b").build();

        assertEquals(Map.of("title", "a;b"), header.fromString(header.toString(link)).getParams());
    }

    @Test
    void aParameterNameThatIsNoTokenIsRefused() {
        Link link = Link.fromUri(TARGET).param("rel=\"admin\";x", "y").build();

        assertThrows(IllegalArgumentException.class, link::toString);
        assertThrows(IllegalArgumentException.class, () -> header.toString(link));
    }

    @Test
    void aControlCharacterInAValueIsRefused() {
        Link link = Link.fromUri(TARGET).title("a\rb").build();

        assertThrows(IllegalArgumentException.class, link::toString);
        assertThrows(IllegalArgumentException.class, () -> header.toString(link));
    }

    @Test
    void aTabAndTheSpacesOfAQuotedValueAreKept() {
        Link link = Link.fromUri(TARGET).title(" a\tb ").build();

        assertEquals(" a\tb ", header.fromString(header.toString(link)).getTitle());
    }
}

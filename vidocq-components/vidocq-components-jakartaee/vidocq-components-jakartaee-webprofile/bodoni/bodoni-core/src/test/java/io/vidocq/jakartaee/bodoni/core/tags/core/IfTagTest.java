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

package io.vidocq.jakartaee.bodoni.core.tags.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.bodoni.core.testing.TagHarness;
import io.vidocq.jakartaee.bodoni.core.testing.TestPageContext;

import jakarta.servlet.jsp.JspTagException;
import jakarta.servlet.jsp.PageContext;

import org.junit.jupiter.api.Test;

class IfTagTest {

    @Test
    void trueRendersTheBody() throws Exception {
        IfTag tag = new IfTag();
        tag.setTest(true);
        assertEquals("body", TagHarness.run(tag, TestPageContext.create(), p -> p.getOut().print("body")));
    }

    @Test
    void falseSkipsTheBody() throws Exception {
        IfTag tag = new IfTag();
        tag.setTest(false);
        assertEquals("", TagHarness.run(tag, TestPageContext.create(), p -> p.getOut().print("body")));
    }

    @Test
    void exportsTheConditionInTheRequestedScope() throws Exception {
        TestPageContext pc = TestPageContext.create();
        IfTag tag = new IfTag();
        tag.setTest(true);
        tag.setVar("r");
        tag.setScope("request");
        TagHarness.run(tag, pc, p -> { });
        assertTrue(assertInstanceOf(Boolean.class, pc.getAttribute("r", PageContext.REQUEST_SCOPE)));
    }

    @Test
    void reusedInstanceFollowsTheNewAttributes() throws Exception {
        TestPageContext pc = TestPageContext.create();
        IfTag tag = new IfTag();
        tag.setTest(true);
        assertEquals("x", TagHarness.run(tag, pc, p -> p.getOut().print("x")));
        tag.setTest(false);
        tag.setVar("r");
        assertEquals("", TagHarness.run(tag, pc, p -> p.getOut().print("x")));
        assertFalse(assertInstanceOf(Boolean.class, pc.getAttribute("r", PageContext.PAGE_SCOPE)));
    }

    @Test
    void anInvalidScopeIsATagException() {
        TestPageContext pc = TestPageContext.create();
        IfTag tag = new IfTag();
        tag.setTest(true);
        tag.setVar("r");
        tag.setScope("invalid");

        JspTagException e = assertThrows(JspTagException.class,
                () -> TagHarness.run(tag, pc, p -> p.getOut().print("body")));

        assertEquals("c:if: Invalid scope: invalid", e.getMessage());
        assertInstanceOf(IllegalArgumentException.class, e.getCause());
        assertNull(pc.getAttribute("r", PageContext.PAGE_SCOPE));
    }

    @Test
    void releaseForgetsTheScope() throws Exception {
        TestPageContext pc = TestPageContext.create();
        IfTag tag = new IfTag();
        tag.setScope("invalid");
        tag.release();
        tag.setTest(true);
        tag.setVar("r");

        assertEquals("body", TagHarness.run(tag, pc, p -> p.getOut().print("body")));
        assertTrue(assertInstanceOf(Boolean.class, pc.getAttribute("r", PageContext.PAGE_SCOPE)));
    }
}

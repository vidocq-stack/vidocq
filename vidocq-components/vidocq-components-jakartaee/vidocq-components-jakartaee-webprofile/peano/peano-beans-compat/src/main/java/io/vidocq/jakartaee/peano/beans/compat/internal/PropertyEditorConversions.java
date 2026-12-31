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
package io.vidocq.jakartaee.peano.beans.compat.internal;

import io.vidocq.jakartaee.peano.spi.ConversionResult;
import io.vidocq.jakartaee.peano.spi.TypeConversionProvider;
import java.beans.PropertyEditorManager;
import jakarta.el.ELException;

/** Registry integration deliberately enabled by installing this optional module. */
public final class PropertyEditorConversions implements TypeConversionProvider {
    public PropertyEditorConversions() {}
    @Override public int priority() { return Integer.MIN_VALUE; }
    @Override public ConversionResult convert(Object value,Class<?> target) {
        if (!(value instanceof String text)) return ConversionResult.unhandled();
        try {
            var editor=PropertyEditorManager.findEditor(target);
            if (editor==null) return ConversionResult.unhandled();
            editor.setAsText(text);
            return ConversionResult.handled(target.cast(editor.getValue()));
        } catch (RuntimeException failure) {
            if (text.isEmpty()) return ConversionResult.handled(null);
            throw new ELException("Cannot convert text to "+target.getName(),failure);
        }
    }
}


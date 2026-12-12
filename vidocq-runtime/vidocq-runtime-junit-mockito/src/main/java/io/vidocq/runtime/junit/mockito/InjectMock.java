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
package io.vidocq.runtime.junit.mockito;

import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A field of a {@code @VidocqTest} class that holds a new Mockito mock before each test method; every client proxy of
 * the bean the field's type and qualifiers select delegates to that mock until the method ends, passed or failed. The
 * application is not restarted.
 *
 * <pre>{@code
 * @VidocqTest
 * class OrderResourceTest {
 *
 *     @InjectMock
 *     PaymentClient payments;
 *
 *     @Test
 *     void refusedPaymentGivesA402(VidocqApplication application) {
 *         when(payments.charge(any())).thenReturn(Charge.REFUSED);
 *         assertEquals(402, application.post("/orders", "application/json", "{}").status());
 *     }
 * }
 * }</pre>
 *
 * <p>The bean must have a normal scope ({@code @ApplicationScoped}, {@code @RequestScoped}, ...): a {@code @Dependent}
 * or {@code @Singleton} bean has no client proxy to redirect. The mock answers without the bean's interceptors.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
@ExtendWith(InjectMockExtension.class)
public @interface InjectMock {
}

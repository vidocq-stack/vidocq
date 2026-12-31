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
module io.vidocq.microprofile.grimm.core {
  requires org.eclipse.microprofile.openapi;
  requires jakarta.ws.rs;
  requires jakarta.annotation;
  requires org.eclipse.microprofile.config;

  exports io.vidocq.microprofile.grimm.internal to io.vidocq.microprofile.grimm.cdi.vauban, io.vidocq.microprofile.grimm.processor;
  exports io.vidocq.microprofile.grimm.internal.config to io.vidocq.microprofile.grimm.cdi.vauban;
  exports io.vidocq.microprofile.grimm.internal.merger to io.vidocq.microprofile.grimm.cdi.vauban;
  exports io.vidocq.microprofile.grimm.internal.schema to io.vidocq.microprofile.grimm.cdi.vauban, io.vidocq.microprofile.grimm.processor;
  exports io.vidocq.microprofile.grimm.internal.reader;
  // CG-06 — compile-time OpenAPI contributions ($$GrimmModel companions).
  exports io.vidocq.microprofile.grimm.spi.gen;
  uses io.vidocq.microprofile.grimm.spi.gen.OpenApiContribution;

  provides org.eclipse.microprofile.openapi.spi.OASFactoryResolver
      with io.vidocq.microprofile.grimm.internal.factory.GrimmOASFactoryResolver;
}


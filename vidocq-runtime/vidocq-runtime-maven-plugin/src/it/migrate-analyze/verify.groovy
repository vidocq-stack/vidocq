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

String log = new File(basedir, 'build.log').text

// 1. The report of the command, in the build log, whose [INFO] prefix is Maven's.
assert log.contains('[INFO] Migration analysis: spring-boot (detected)')
assert log.contains('[INFO] == Blockers: NONE_YET (1)')
assert log.contains('NONE_YET  dependency org.springframework.boot:spring-boot-starter-validation -> None yet')
assert log.contains('[INFO] == Changes: CHANGE (')
assert log.contains('CHANGE  dependency org.springframework.boot:spring-boot-starter-web ->')
assert log.contains('SAME  key server.port -> `vidocq.http.port`')
assert log.contains('[INFO] Summary: 1 blockers, ') && log.contains(' same, 0 not read, ')

// 2. A given directory and source: the pom and the sources are not read, a path is relative to the directory.
assert log.contains('[INFO] Migration analysis: spring-boot (given)')
assert log.contains('[INFO] Summary: 0 blockers, 1 changes, 2 same, 0 not read, 0 not in the table; 1 files read, 0 skipped')
assert log.contains('[INFO] application.yml:2  SAME  key server.port') : 'paths are relative to the given directory'

// 3. failOnBlockers: the build fails after the report, and names the blockers.
assert log.contains('[ERROR] Failed to execute goal io.vidocq.runtime:vidocq-runtime-maven-plugin:')
assert log.contains('vidocq:migrate-analyze: 1 blocker (-Dvidocq.migrate.failOnBlockers), see the report')

// 4. A source nobody knows.
assert log.contains("vidocq:migrate-analyze: unknown source 'tomcat' (spring-boot, quarkus, jakarta-ee-server, open-liberty, glassfish, wildfly)")

// It reads the project and writes nothing: no target/ folder, the sources as they were.
assert !new File(basedir, 'target').exists() : 'the goal writes nothing'
assert new File(basedir, 'src/main/resources/application.yml').text.startsWith('server:\n  port: 8081\n')
return true

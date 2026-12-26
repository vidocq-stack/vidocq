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

// No project: Maven ran on its stub project, in the folder, and the goal analysed the folder, the source found in the
// imports of the sources.
assert !new File(basedir, 'pom.xml').exists()
assert log.contains('@ standalone-pom ---')
assert log.contains('[INFO] Migration analysis: spring-boot (detected)')
assert log.contains('[INFO] == Blockers: NONE_YET (1)')
assert log.contains('src/main/java/com/example/it/Demo.java:16  NONE_YET  annotation @org.springframework.scheduling.annotation.Scheduled -> None yet')
assert log.contains('src/main/resources/application.yml:2  SAME  key server.port -> `vidocq.http.port`')
assert log.contains('[INFO] Summary: 1 blockers, 1 changes, 4 same, 0 not read, 0 not in the table; 2 files read, 0 skipped')

// vidocq.migrate.failOnBlockers: the second run fails after its report, and says why.
assert log.count('[INFO] Migration analysis: spring-boot (detected)') == 2 : 'the report is printed before the build fails'
assert log.contains('[ERROR] Failed to execute goal io.vidocq.runtime:vidocq-runtime-maven-plugin:')
assert log.contains('vidocq:migrate-analyze: 1 blocker (-Dvidocq.migrate.failOnBlockers), see the report')
assert !new File(basedir, 'target').exists() : 'the goal writes nothing'
return true

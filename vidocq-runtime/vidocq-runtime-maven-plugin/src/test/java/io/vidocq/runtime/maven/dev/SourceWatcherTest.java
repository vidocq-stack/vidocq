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
package io.vidocq.runtime.maven.dev;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Sanity coverage of {@link SourceWatcher}. The macOS {@code WatchService} polls every 2 s, so timeouts are generous
 * and we use a sub-dir with at least one pre-existing file to avoid the first-event missed bug. The factory
 * {@code on(dirs, debounce)} keeps the JDK's watcher, on macOS too.
 */
class SourceWatcherTest {

    private static final String BURST_MAIN = "burst/main";
    private static final String BURST_TEST = "burst/test";

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void awaitChange_detects_a_relevant_file_modification(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("Hello.java");
        Files.writeString(file, "class Hello {}");

        try (SourceWatcher watcher = SourceWatcher.on(List.of(tmp), Duration.ofMillis(50))) {
            AtomicBoolean changed = new AtomicBoolean();
            CountDownLatch threadStarted = new CountDownLatch(1);
            Thread t = new Thread(() -> {
                threadStarted.countDown();
                try {
                    changed.set(watcher.awaitChange());
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });
            t.start();
            threadStarted.await();

            // Wait for the watcher to block on its keys before we touch the file —
            // otherwise on slow CI the modification may land before it waits.
            awaitBlocked(t);
            Files.writeString(file, "class Hello { /* edit */ }");

            t.join(TimeUnit.SECONDS.toMillis(15));
            assertFalse(t.isAlive(), "watcher should have returned by now");
            assertTrue(changed.get(), "awaitChange should report a change");
        }
    }

    /** BUG-20261128-03: an extension in capitals is watched whatever the default locale, Turkish included. */
    @Test
    void an_extension_in_capitals_is_watched_in_a_turkish_locale() {
        Locale before = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            assertTrue(SourceWatcher.isWatchedExtension("application.PROPERTIES"));
            assertTrue(SourceWatcher.isWatchedExtension("Main.JAVA"));
        } finally {
            Locale.setDefault(before);
        }
    }

    /** BUG-20261205-02: vidocq:generate compiles a page from these files. */
    @Test
    void the_files_of_a_jakarta_page_are_watched() {
        for (String file : List.of("index.jsp", "feed.jspx", "menu.jspf", "price.tag", "price.tagx", "shop.tld")) {
            assertTrue(SourceWatcher.isWatchedExtension(file), file);
        }
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void awaitChange_ignores_files_with_unwatched_extensions(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("ignore.log"), "noise");

        try (SourceWatcher watcher = SourceWatcher.on(List.of(tmp), Duration.ofMillis(50))) {
            AtomicInteger result = new AtomicInteger(-1);
            Thread t = new Thread(() -> {
                try {
                    result.set(watcher.awaitChange() ? 1 : 0);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });
            t.start();
            awaitBlocked(t);
            // .log is NOT in the watched set — this must not wake up awaitChange.
            Files.writeString(tmp.resolve("ignore.log"), "noise updated");

            t.join(2000);
            // Either the thread is still parked (good — we ignored the event),
            // or the watcher fired due to some other system event we cannot
            // control on macOS; in either case .log alone must never wake it.
            if (!t.isAlive()) {
                // If it did wake up, the only legitimate reason would be a directory
                // event that happened to carry an unrelated .java file — which
                // does not happen in this tmp dir. So the result must be 0.
                assertEquals(0, result.get(),
                        "watcher woke up but reported a change for .log, which is filtered out");
            }
            t.interrupt();
            t.join(1000);
        }
    }

    @Test
    void aFileUnderATestRootIsATestChange(@TempDir Path tmp) {
        Path testRoot = tmp.resolve("src/test/java").toAbsolutePath().normalize();

        assertTrue(SourceWatcher.under(tmp.resolve("src/test/java/a/BTest.java"), List.of(testRoot)));
        assertFalse(SourceWatcher.under(tmp.resolve("src/main/java/a/B.java"), List.of(testRoot)));
        assertFalse(SourceWatcher.under(tmp.resolve("src/test/javax/C.java"), List.of(testRoot)));
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void awaitChanges_tells_a_test_change_from_a_main_one(@TempDir Path tmp) throws Exception {
        Path main = Files.createDirectories(tmp.resolve("src/main/java"));
        Path test = Files.createDirectories(tmp.resolve("src/test/java"));
        Path testFile = test.resolve("HelloTest.java");
        Files.writeString(main.resolve("Hello.java"), "class Hello {}");
        Files.writeString(testFile, "class HelloTest {}");

        try (SourceWatcher watcher = SourceWatcher.on(List.of(main), List.of(test), Duration.ofMillis(50))) {
            AtomicReference<SourceWatcher.Change> change = new AtomicReference<>();
            Thread t = new Thread(() -> {
                try {
                    change.set(watcher.awaitChanges());
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });
            t.start();
            awaitBlocked(t);
            Files.writeString(testFile, "class HelloTest { /* edit */ }");

            t.join(TimeUnit.SECONDS.toMillis(15));
            assertFalse(t.isAlive(), "watcher should have returned by now");
            assertEquals(new SourceWatcher.Change(false, true), change.get());
        }
    }

    /** #138: a test directory created after the start, such as a first src/test/java, is watched from then on. */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void a_test_directory_created_later_is_watched(@TempDir Path tmp) throws Exception {
        Path main = Files.createDirectories(tmp.resolve("src/main/java"));
        Files.writeString(main.resolve("Hello.java"), "class Hello {}");
        Path test = tmp.resolve("src/test/java");

        try (SourceWatcher watcher = SourceWatcher.on(List.of(main), List.of(test), Duration.ofMillis(50))) {
            AtomicReference<SourceWatcher.Change> change = new AtomicReference<>();
            Thread t = new Thread(() -> {
                try {
                    change.set(watcher.awaitChanges());
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });
            t.start();
            awaitBlocked(t);
            Files.createDirectories(test.resolve("a"));
            Files.writeString(test.resolve("a/HelloTest.java"), "class HelloTest {}");

            t.join(TimeUnit.SECONDS.toMillis(20));
            assertFalse(t.isAlive(), "the new test directory was never seen");
            assertEquals(new SourceWatcher.Change(false, true), change.get());
        }
    }

    /**
     * A package directory created while the watcher runs, with a file written into it at once, as {@code mkdir -p}
     * followed by an editor's save does: the file is seen, and so is a later edit of it (BUG-20261030-03, reported by
     * the vidocq-tutorial session against {@code vidocq dev}).
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void a_package_created_later_and_its_files_are_watched(@TempDir Path tmp) throws Exception {
        Path test = Files.createDirectories(tmp.resolve("src/test/java"));
        Path library = Files.createDirectories(test.resolve("com/example/library"));
        Files.writeString(library.resolve("HelloTest.java"), "class HelloTest {}");

        try (SourceWatcher watcher = SourceWatcher.on(List.of(), List.of(test), Duration.ofMillis(50))) {
            Path book = library.resolve("book");
            Files.createDirectories(book);
            Path bookTest = book.resolve("BookTest.java");
            Files.writeString(bookTest, "class BookTest {}");
            assertEquals(new SourceWatcher.Change(false, true), awaitWithin(watcher, 25),
                    "the new package's first file was missed");

            FileTime first = Files.getLastModifiedTime(bookTest);
            Files.writeString(bookTest, "class BookTest { /* edit */ }");
            // A modification time the polling watcher of macOS tells from the first one, without waiting a second.
            Files.setLastModifiedTime(bookTest, FileTime.fromMillis(first.toMillis() + 2_000));
            assertEquals(new SourceWatcher.Change(false, true), awaitWithin(watcher, 25),
                    "an edit in the new package was missed");
        }
    }

    /** {@link SourceWatcher#awaitChanges} on another thread, or {@code null} after {@code seconds}. */
    private static SourceWatcher.Change awaitWithin(SourceWatcher watcher, int seconds) throws InterruptedException {
        AtomicReference<SourceWatcher.Change> change = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                change.set(watcher.awaitChanges());
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        t.setDaemon(true);
        t.start();
        t.join(TimeUnit.SECONDS.toMillis(seconds));
        if (t.isAlive()) {
            t.interrupt();
        }
        return change.get();
    }

    /** The events of a burst, a main and a test edit and a new package, collapse into one change of both kinds. */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void a_burst_within_the_debounce_window_is_one_change(@TempDir Path tmp) throws Exception {
        Path main = Files.createDirectories(tmp.resolve(BURST_MAIN));
        Path test = Files.createDirectories(tmp.resolve(BURST_TEST));
        Path mainFile = main.resolve("Hello.java");
        Path testFile = test.resolve("HelloTest.java");
        Files.writeString(mainFile, "class Hello { /* before the burst */ }");
        Files.writeString(testFile, "class HelloTest { /* before the burst */ }");

        try (SourceWatcher watcher = SourceWatcher.on(List.of(main), List.of(test), Duration.ofSeconds(4))) {
            // The directories are registered: the events queue up until awaitChanges takes them.
            Files.writeString(mainFile, "class Hello { /* burst */ }");
            Files.createDirectories(main.resolve("pkg"));
            Files.writeString(main.resolve("pkg/World.java"), "package pkg; class World {}");
            Files.writeString(testFile, "class HelloTest { /* burst */ }");

            assertEquals(new SourceWatcher.Change(true, true), watcher.awaitChanges());
        }
    }

    /**
     * Vidocq/vidocq#799: the pom is watched, alone of its directory: a save of it is a main change, and neither another
     * file nor a directory next to it, such as {@code target/}, is watched.
     */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void aWatchedFileIsAMainChangeAndNothingElseOfItsDirectoryIs(@TempDir Path tmp) throws Exception {
        Path main = Files.createDirectories(tmp.resolve("src/main/java"));
        Path pom = Files.writeString(tmp.resolve("pom.xml"), "<project/>");
        Files.writeString(tmp.resolve("other.xml"), "<other/>");

        try (SourceWatcher watcher = SourceWatcher.on(List.of(main), List.of(), List.of(pom), Duration.ofMillis(50),
                Duration.ZERO)) {
            Files.createDirectories(tmp.resolve("target/classes"));
            Files.writeString(tmp.resolve("target/classes/generated.xml"), "<generated/>");
            Files.writeString(tmp.resolve("other.xml"), "<other edited=\"true\"/>");
            assertNull(changeWithin(watcher, Duration.ofSeconds(2)), "nothing watched changed");

            Files.writeString(pom, "<project><dependencies/></project>");
            assertEquals(new SourceWatcher.Change(true, false), watcher.awaitChanges());
        }
    }

    /** Vidocq/vidocq#799, where the JDK's watcher polls: a watcher that reads the file times reads the pom too. */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void aWatcherReadingTheFileTimesReportsASaveOfAWatchedFile(@TempDir Path tmp) throws Exception {
        Path main = Files.createDirectories(tmp.resolve("src/main/java"));
        Path pom = Files.writeString(tmp.resolve("pom.xml"), "<project/>");

        try (SourceWatcher watcher = SourceWatcher.readingFileTimes(List.of(main), List.of(), List.of(pom),
                Duration.ofMillis(50), Duration.ofMillis(20))) {
            Files.writeString(pom, "<project><dependencies/></project>");
            Files.setLastModifiedTime(pom, FileTime.fromMillis(Files.getLastModifiedTime(pom).toMillis() + 2_000));

            assertEquals(new SourceWatcher.Change(true, false), watcher.awaitChanges());
        }
    }

    /** The change {@code watcher} reports within {@code wait}; {@code null} when it reports none. */
    private static SourceWatcher.Change changeWithin(SourceWatcher watcher, Duration wait) throws InterruptedException {
        AtomicReference<SourceWatcher.Change> change = new AtomicReference<>();
        Thread t = Thread.ofVirtual().start(() -> {
            try {
                change.set(watcher.awaitChanges());
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        t.join(wait);
        t.interrupt();
        t.join();
        return change.get();
    }

    /** Waits until {@code watching} blocks in the watcher, waiting for an event. */
    private static void awaitBlocked(Thread watching) throws InterruptedException {
        assertTrue(Poll.until(Duration.ofSeconds(5), () -> watching.getState() == Thread.State.WAITING
                || watching.getState() == Thread.State.TIMED_WAITING), "the watcher waits for a change");
    }

    /**
     * Vidocq/vidocq#651: the JDK's watcher of macOS polls every 2 s, so the watcher reads the file times itself. The
     * interval is set by the goal; zero keeps the JDK's watcher.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacOsTheWatcherReadsTheFileTimesItself(@TempDir Path tmp) throws Exception {
        try (SourceWatcher watcher = SourceWatcher.on(List.of(tmp), List.of(), Duration.ofMillis(50),
                Duration.ofMillis(200))) {
            assertTrue(watcher.readsFileTimes());
        }
        try (SourceWatcher watcher = SourceWatcher.on(List.of(tmp), List.of(), Duration.ofMillis(50), Duration.ZERO)) {
            assertFalse(watcher.readsFileTimes(), "zero keeps the JDK's watcher");
        }
    }

    /** Vidocq/vidocq#651: the JDK's watcher of Linux is told of each save by the kernel, it stays. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheWatcherKeepsTheJdkOne(@TempDir Path tmp) throws Exception {
        try (SourceWatcher watcher = SourceWatcher.on(List.of(tmp), List.of(), Duration.ofMillis(50),
                Duration.ofMillis(200))) {
            assertFalse(watcher.readsFileTimes());
        }
    }

    /** Vidocq/vidocq#651: a watcher that reads the file times reports a save, of its kind, as the JDK's one does. */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void aWatcherReadingTheFileTimesReportsASave(@TempDir Path tmp) throws Exception {
        Path main = Files.createDirectories(tmp.resolve("src/main/java"));
        Path test = Files.createDirectories(tmp.resolve("src/test/java"));
        Path testFile = Files.writeString(test.resolve("HelloTest.java"), "class HelloTest {}");
        Files.writeString(main.resolve("Hello.java"), "class Hello {}");

        try (SourceWatcher watcher = SourceWatcher.readingFileTimes(List.of(main), List.of(test),
                Duration.ofMillis(50), Duration.ofMillis(20))) {
            assertTrue(watcher.readsFileTimes());
            Files.writeString(testFile, "class HelloTest { /* edit */ }");
            Files.setLastModifiedTime(testFile,
                    FileTime.fromMillis(Files.getLastModifiedTime(testFile).toMillis() + 2_000));

            assertEquals(new SourceWatcher.Change(false, true), watcher.awaitChanges());
        }
    }

    /** Vidocq/vidocq#651: closing a watcher that reads the file times ends its wait, as for the JDK's one. */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void closingAWatcherReadingTheFileTimesEndsTheWait(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("Hello.java"), "class Hello {}");
        SourceWatcher watcher = SourceWatcher.readingFileTimes(List.of(tmp), List.of(), Duration.ofMillis(50),
                Duration.ofMillis(20));
        AtomicReference<SourceWatcher.Change> change = new AtomicReference<>(new SourceWatcher.Change(true, true));
        Thread t = Thread.ofVirtual().start(() -> {
            try {
                change.set(watcher.awaitChanges());
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        awaitBlocked(t);

        watcher.close();

        t.join();
        assertNull(change.get(), "a closed watcher reports no change");
    }

    @Test
    void noDirectoryAtAllIsNoError() {
        assertDoesNotThrow(() -> {
            try (var _ = SourceWatcher.on(List.of(), List.of(), Duration.ofMillis(50))) {
                // nothing to watch, and no exception
            }
        });
    }

    /**
     * BUG-20261117-05: what a watcher would have reported, had it been there since a given time. The watched files
     * of the directories whose time is not before it, in milliseconds, in the order of their paths.
     */
    @Test
    void savedSinceListsTheWatchedFilesThatAreNotOlder(@TempDir Path tmp) throws Exception {
        Instant since = Instant.parse("2026-11-17T04:23:26Z");
        Path java = tmp.resolve("src/main/java");
        Path resources = tmp.resolve("src/main/resources");
        Path saved = file(java.resolve("acme/Menu.java"), since.plusSeconds(1));
        Path savedAtOnce = file(resources.resolve("vidocq.properties"), since);
        file(java.resolve("acme/Tally.java"), since.minusMillis(1));
        file(resources.resolve("logo.png"), since.plusSeconds(1));

        assertEquals(List.of(saved, savedAtOnce),
                SourceWatcher.savedSince(List.of(resources, java, tmp.resolve("absent")), FileTime.from(since)));
    }

    /**
     * BUG-20261117-07: the same files, up to a time that is left out: what was saved from one time to another.
     * Without an end, every later file.
     */
    @Test
    void savedBetweenLeavesOutTheFilesOfTheEndAndLater(@TempDir Path tmp) throws Exception {
        Instant since = Instant.parse("2026-11-17T04:23:26Z");
        Instant before = since.plusSeconds(30);
        Path java = tmp.resolve("src/main/java");
        Path first = file(java.resolve("acme/Menu.java"), since);
        Path last = file(java.resolve("acme/Tally.java"), before.minusMillis(1));
        Path atTheEnd = file(java.resolve("acme/Basket.java"), before);
        file(java.resolve("acme/Receipt.java"), since.minusMillis(1));

        assertEquals(List.of(first, last),
                SourceWatcher.savedBetween(List.of(java), FileTime.from(since), FileTime.from(before)));
        assertEquals(List.of(atTheEnd, first, last),
                SourceWatcher.savedBetween(List.of(java), FileTime.from(since), null));
    }

    private static Path file(Path file, Instant time) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "content");
        Files.setLastModifiedTime(file, FileTime.from(time));
        return file;
    }
}

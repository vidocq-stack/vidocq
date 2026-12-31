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
package io.vidocq.runtime.soak.app;

import io.vidocq.jakartaee.mansart.pool.core.MansartDataSource;
import io.vidocq.jakartaee.mansart.pool.PoolMetrics;

import com.sun.management.GarbageCollectorMXBean;
import com.sun.management.GcInfo;

import jakarta.inject.Inject;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The measures of this process, one {@code name=value} line each. With {@code ?gc=true} it collects first and adds
 * {@code live_heap}, what the heap holds after a full collection: the measure that shows a leak. The descriptors,
 * resident set, threads and the CPU
 * time of the compiler and {@code java} threads come from {@code /proc}, so they are read on Linux only.
 */
@WebServlet("/soak/metrics")
public class MetricsServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Inject
    transient DataSource dataSource;

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        boolean collect = "true".equals(request.getParameter("gc"));
        if (collect) {
            System.gc();
        }
        long collected = System.nanoTime();
        response.setContentType("text/plain");
        PrintWriter out = response.getWriter();
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        line(out, "heap_used", heap.getUsed());
        if (collect) {
            line(out, "live_heap", heap.getUsed());
            // What the application allocated between the collection and the reading is in live_heap.
            line(out, "gc_read_us", (System.nanoTime() - collected) / 1_000);
        }
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if ((pool.getName().contains("Old") || pool.getName().contains("Tenured")) && pool.getCollectionUsage() != null) {
                line(out, "old_after_gc", pool.getCollectionUsage().getUsed());
            }
        }
        afterLastCollection(out);
        line(out, "classes", ManagementFactory.getClassLoadingMXBean().getLoadedClassCount());
        line(out, "direct_bytes", ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class).stream()
                .mapToLong(BufferPoolMXBean::getMemoryUsed).sum());
        line(out, "gc_count", ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(b -> Math.max(0, b.getCollectionCount())).sum());
        process(out);
        for (Map.Entry<String, Long> threads : ThreadTimes.read(Path.of("/proc/self/task")).entrySet()) {
            line(out, threads.getKey(), threads.getValue());
        }
        pool(out);
    }

    /** What the heap held after the most recent collection of any collector: no collection is asked for. */
    private static void afterLastCollection(PrintWriter out) {
        List<String> heapPools = ManagementFactory.getMemoryPoolMXBeans().stream()
                .filter(p -> p.getType() == MemoryType.HEAP)
                .map(MemoryPoolMXBean::getName)
                .toList();
        ManagementFactory.getPlatformMXBeans(GarbageCollectorMXBean.class).stream()
                .map(GarbageCollectorMXBean::getLastGcInfo)
                .filter(Objects::nonNull)
                .max(Comparator.comparingLong(GcInfo::getEndTime))
                .ifPresent(last -> line(out, "heap_after_gc", last.getMemoryUsageAfterGc().entrySet().stream()
                        .filter(e -> heapPools.contains(e.getKey()))
                        .mapToLong(e -> e.getValue().getUsed())
                        .sum()));
    }

    private static void process(PrintWriter out) throws IOException {
        Path status = Path.of("/proc/self/status");
        if (!Files.exists(status)) {
            return;
        }
        for (String entry : Files.readAllLines(status)) {
            if (entry.startsWith("VmRSS:")) {
                line(out, "rss_kb", number(entry));
            } else if (entry.startsWith("Threads:")) {
                line(out, "threads", number(entry));
            }
        }
        long descriptors = 0;
        long sockets = 0;
        try (DirectoryStream<Path> open = Files.newDirectoryStream(Path.of("/proc/self/fd"))) {
            for (Path descriptor : open) {
                descriptors++;
                if (isSocket(descriptor)) {
                    sockets++;
                }
            }
        }
        line(out, "fds", descriptors);
        line(out, "sockets", sockets);
    }

    private static boolean isSocket(Path descriptor) {
        try {
            return Files.readSymbolicLink(descriptor).toString().startsWith("socket:");
        } catch (IOException _) {
            return false; // closed since the directory was listed
        }
    }

    private static long number(String entry) {
        return Long.parseLong(entry.replaceAll("\\D", ""));
    }

    private void pool(PrintWriter out) {
        try {
            PoolMetrics metrics = dataSource.unwrap(MansartDataSource.class).snapshot();
            line(out, "pool_active", metrics.active());
            line(out, "pool_waiting", metrics.waiting());
            line(out, "pool_idle", metrics.idle());
            line(out, "pool_leaks", metrics.totalLeaks());
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void line(PrintWriter out, String name, long value) {
        out.print(name);
        out.print('=');
        out.print(value);
        out.print('\n');
    }
}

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

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * How long a blocking socket write from a virtual thread waits for a slow reader over loopback, with and without a
 * probe that unparks the writer every {@code probe} ms (BUG-20270102-07, BENCH-20270102-01). JDK only, run from a
 * checkout: {@code java chappe-bench/tools/WriteWakeup.java <mode>}, with the system properties of each mode.
 *
 * <ul>
 *   <li>{@code write}: a server writes {@code -Dmib} MiB in {@code -Dchunk}-byte writes to a reader that pauses
 *       {@code -Dnap} ms after each 64 KiB ({@code 0}: reads flat out); prints the longest write call and the
 *       throughput. {@code -Dsnd} sets {@code SO_SNDBUF} ({@code 0}: autotuning).
 *   <li>{@code trickle}: a reader of {@code -Drate} KiB/s (1 KiB reads) for {@code -Dsecs} s; prints the longest write
 *       call and every call over 500 ms. {@code -Drcv} sets the reader's {@code SO_RCVBUF} ({@code 0}: autotuning).
 *   <li>{@code stalled}: a reader takes 1 MiB, then stops for 6 s; prints the writes that returned after the first
 *       second of the stall, probed every 100 ms.
 *   <li>{@code stream}: the {@code write} mode through a {@code java.net.Socket} output stream, 16 MiB, a reader of
 *       64 KiB every 100 ms.
 * </ul>
 */
public class WriteWakeup {

    public static void main(String[] args) throws Exception {
        switch (args.length == 0 ? "" : args[0]) {
            case "write" -> write();
            case "trickle" -> trickle();
            case "stalled" -> stalled();
            case "stream" -> stream();
            default -> System.err.println("usage: java WriteWakeup.java write|trickle|stalled|stream");
        }
        System.exit(0);
    }

    private static void write() throws Exception {
        int mib = Integer.getInteger("mib", 16), nap = Integer.getInteger("nap", 100), probe = Integer.getInteger("probe", 0);
        int chunk = Integer.getInteger("chunk", 16384), snd = Integer.getInteger("snd", 0);
        long total = mib * 1024L * 1024;
        var ss = ServerSocketChannel.open().bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        int port = ((InetSocketAddress) ss.getLocalAddress()).getPort();
        long[] max = new long[1];
        long t0 = System.nanoTime();
        Thread srv = Thread.ofVirtual().start(() -> {
            try (var ch = ss.accept()) {
                if (snd > 0) ch.setOption(StandardSocketOptions.SO_SNDBUF, snd);
                var buf = ByteBuffer.allocate(chunk);
                long sent = 0;
                Thread me = Thread.currentThread();
                var inWrite = new AtomicBoolean();
                Thread prober = probe > 0 ? Thread.ofVirtual().start(() -> {
                    while (!Thread.currentThread().isInterrupted()) {
                        try {
                            Thread.sleep(probe);
                        } catch (InterruptedException e) {
                            return;
                        }
                        if (inWrite.get()) LockSupport.unpark(me);
                    }
                }) : null;
                while (sent < total) {
                    buf.clear();
                    buf.limit((int) Math.min(chunk, total - sent));
                    while (buf.hasRemaining()) {
                        long s = System.nanoTime();
                        inWrite.set(true);
                        int n = ch.write(buf);
                        inWrite.set(false);
                        max[0] = Math.max(max[0], System.nanoTime() - s);
                        sent += n;
                    }
                }
                if (prober != null) prober.interrupt();
            } catch (IOException e) {
                e.printStackTrace();
            }
        });
        try (var s = new Socket()) {
            s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            var in = s.getInputStream();
            byte[] f = new byte[16384];
            long got = 0;
            long since = 0;
            while (got < total) {
                int n = in.read(f);
                if (n < 0) break;
                got += n;
                since += n;
                if (nap > 0 && since >= 65536) {
                    since -= 65536;
                    Thread.sleep(nap);
                }
            }
            srv.join();
            long ms = (System.nanoTime() - t0) / 1_000_000;
            System.out.printf(
                    "write mib=%d nap=%d probe=%d chunk=%d snd=%d: total %d ms, %.1f MiB/s, longest write call %d ms%n",
                    mib, nap, probe, chunk, snd, ms, total / 1048576.0 / (ms / 1000.0), max[0] / 1_000_000);
        }
    }

    private static void trickle() throws Exception {
        int rate = Integer.getInteger("rate", 8), probe = Integer.getInteger("probe", 250), secs = Integer.getInteger("secs", 40);
        int rcv = Integer.getInteger("rcv", 0);
        var ss = ServerSocketChannel.open().bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        int port = ((InetSocketAddress) ss.getLocalAddress()).getPort();
        long[] max = new long[1];
        long t0 = System.nanoTime();
        var gaps = new ConcurrentLinkedQueue<Long>();
        Thread.ofVirtual().start(() -> {
            try (var ch = ss.accept()) {
                Thread me = Thread.currentThread();
                if (probe > 0) {
                    Thread.ofVirtual().start(() -> {
                        while (true) {
                            try {
                                Thread.sleep(probe);
                            } catch (InterruptedException e) {
                                return;
                            }
                            LockSupport.unpark(me);
                        }
                    });
                }
                var buf = ByteBuffer.allocate(16384);
                while (true) {
                    buf.clear();
                    while (buf.hasRemaining()) {
                        long s = System.nanoTime();
                        ch.write(buf);
                        long d = System.nanoTime() - s;
                        if (d > 500_000_000L) gaps.add(d / 1_000_000);
                        max[0] = Math.max(max[0], d);
                    }
                }
            } catch (IOException e) {
                // the reader closed
            }
        });
        try (var s = new Socket()) {
            if (rcv > 0) s.setReceiveBufferSize(rcv);
            s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            var in = s.getInputStream();
            byte[] f = new byte[1024];
            long end = t0 + secs * 1_000_000_000L;
            while (System.nanoTime() < end) {
                in.readNBytes(f, 0, 1024);
                Thread.sleep(1000 / rate);
            }
            System.out.println("trickle rate=" + rate + " KiB/s probe=" + probe + " ms rcv=" + rcv + ": longest write call "
                    + max[0] / 1_000_000 + " ms (a call still waiting at the end is not counted); calls over 500 ms: "
                    + gaps);
        }
    }

    private static void stalled() throws Exception {
        var ss = ServerSocketChannel.open().bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        int port = ((InetSocketAddress) ss.getLocalAddress()).getPort();
        var lastReturn = new AtomicLong(System.nanoTime());
        var returnsDuringStall = new AtomicLong();
        var stallStart = new AtomicLong(Long.MAX_VALUE / 2);
        Thread.ofVirtual().start(() -> {
            try (var ch = ss.accept()) {
                Thread me = Thread.currentThread();
                Thread prober = Thread.ofVirtual().start(() -> {
                    while (true) {
                        try {
                            Thread.sleep(100);
                        } catch (InterruptedException e) {
                            return;
                        }
                        LockSupport.unpark(me);
                    }
                });
                var buf = ByteBuffer.allocate(16384);
                try {
                    while (true) {
                        buf.clear();
                        while (buf.hasRemaining()) {
                            ch.write(buf);
                            long now = System.nanoTime();
                            lastReturn.set(now);
                            if (now > stallStart.get() + 1_000_000_000L) returnsDuringStall.incrementAndGet();
                        }
                    }
                } catch (IOException e) {
                    prober.interrupt();
                }
            } catch (IOException e) {
                // the reader closed
            }
        });
        try (var s = new Socket()) {
            s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            var in = s.getInputStream();
            byte[] f = new byte[65536];
            long got = 0;
            while (got < (1 << 20)) got += in.read(f);
            stallStart.set(System.nanoTime());
            Thread.sleep(6000);
            System.out.println("stalled 6 s, probes every 100 ms: write returns after the first second of the stall "
                    + returnsDuringStall.get() + ", last write return " + (System.nanoTime() - lastReturn.get()) / 1_000_000
                    + " ms before the end");
        }
    }

    private static void stream() throws Exception {
        int probe = Integer.getInteger("probe", 0);
        long total = 16L << 20;
        try (var ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            long[] max = new long[1];
            Thread client = Thread.ofVirtual().start(() -> {
                try (var s = new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort())) {
                    var out = s.getOutputStream();
                    byte[] buf = new byte[16384];
                    Thread me = Thread.currentThread();
                    var inWrite = new AtomicBoolean();
                    Thread prober = probe > 0 ? Thread.ofVirtual().start(() -> {
                        while (true) {
                            try {
                                Thread.sleep(probe);
                            } catch (InterruptedException e) {
                                return;
                            }
                            if (inWrite.get()) LockSupport.unpark(me);
                        }
                    }) : null;
                    for (long sent = 0; sent < total; sent += buf.length) {
                        long t = System.nanoTime();
                        inWrite.set(true);
                        out.write(buf);
                        inWrite.set(false);
                        max[0] = Math.max(max[0], System.nanoTime() - t);
                    }
                    if (prober != null) prober.interrupt();
                } catch (IOException e) {
                    e.printStackTrace();
                }
            });
            try (var peer = ss.accept()) {
                InputStream in = peer.getInputStream();
                byte[] f = new byte[16384];
                long got = 0;
                long since = 0;
                while (got < total) {
                    int n = in.read(f);
                    if (n < 0) break;
                    got += n;
                    since += n;
                    if (since >= 65536) {
                        since -= 65536;
                        Thread.sleep(100);
                    }
                }
            }
            client.join();
            System.out.println("stream probe=" + probe + " ms: longest write call " + max[0] / 1_000_000 + " ms");
        }
    }
}

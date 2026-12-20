package com.wizzardo.epoll;

import com.wizzardo.epoll.readable.ReadableByteArray;
import com.wizzardo.epoll.readable.ReadableData;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public class FdReuseConcurrencyTest {

    static class WorkerThread extends Thread implements ByteBufferProvider {
        private final ByteBufferWrapper byteBufferWrapper = new ByteBufferWrapper(65536);

        WorkerThread(Runnable target, String name) {
            super(target, name);
        }

        @Override
        public ByteBufferWrapper getBuffer() {
            return byteBufferWrapper;
        }
    }

    static class HookedConnection extends Connection {
        volatile boolean doubleCloseHookEnabled = false;
        final CountDownLatch t2PassedIsAlive = new CountDownLatch(1);
        final CountDownLatch t2PausedBeforeClose = new CountDownLatch(1);
        final CountDownLatch releaseT2Close = new CountDownLatch(1);

        HookedConnection(int fd, int ip, int port) {
            super(fd, ip, port);
        }

        @Override
        public boolean isAlive() {
            if (doubleCloseHookEnabled && "closer-2".equals(Thread.currentThread().getName())) {
                boolean result = super.isAlive();
                t2PassedIsAlive.countDown();
                return result;
            }
            return super.isAlive();
        }

        @Override
        protected void setIsAlive(boolean isAlive) {
            if (!isAlive && doubleCloseHookEnabled) {
                String name = Thread.currentThread().getName();
                if ("closer-1".equals(name)) {
                    try {
                        t2PassedIsAlive.await(500, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    super.setIsAlive(false);
                    return;
                } else if ("closer-2".equals(name)) {
                    t2PausedBeforeClose.countDown();
                    try {
                        releaseT2Close.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    super.setIsAlive(false);
                    return;
                }
            }
            super.setIsAlive(isAlive);
        }
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket ss = new ServerSocket(0)) {
            return ss.getLocalPort();
        }
    }

    private static Socket preBoundSocket() throws IOException {
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        s.bind(new InetSocketAddress("127.0.0.1", 0));
        return s;
    }

    private static void connectAndGreet(Socket s, int port, String greeting) throws IOException {
        s.connect(new InetSocketAddress("127.0.0.1", port), 5000);
        s.getOutputStream().write((greeting + "\n").getBytes(StandardCharsets.UTF_8));
        s.getOutputStream().flush();
    }

    private static List<String> readAvailableLines(Socket socket, int timeoutMs) throws IOException {
        List<String> lines = new ArrayList<>();
        socket.setSoTimeout(timeoutMs);
        BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        while (true) {
            try {
                String line = reader.readLine();
                if (line == null) {
                    break;
                }
                lines.add(line);
            } catch (SocketTimeoutException e) {
                break;
            }
        }
        return lines;
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    @Test
    public void testDoubleCloseCausesContinuousMultiMessageLeak() throws Exception {
        Assume.assumeTrue("Requires Linux epoll native library", EpollCore.SUPPORTED);

        int port = findFreePort();
        AtomicInteger connectOrder = new AtomicInteger();
        AtomicReference<HookedConnection> conn0Ref = new AtomicReference<>();
        AtomicReference<HookedConnection> connARef = new AtomicReference<>();
        AtomicReference<HookedConnection> connBRef = new AtomicReference<>();
        CountDownLatch conn0Connected = new CountDownLatch(1);
        CountDownLatch connAConnected = new CountDownLatch(1);
        CountDownLatch connBConnected = new CountDownLatch(1);
        CountDownLatch conn0Disconnected = new CountDownLatch(1);

        EpollServer<HookedConnection> server = new EpollServer<HookedConnection>("127.0.0.1", port) {
            @Override
            protected HookedConnection createConnection(int fd, int ip, int port) {
                return new HookedConnection(fd, ip, port);
            }

            @Override
            protected IOThread<HookedConnection> createIOThread(int number, int divider) {
                return new IOThread<HookedConnection>(number, divider) {
                    private final byte[] drainBuf = new byte[1024];

                    @Override
                    public void onConnect(HookedConnection connection) {
                        int order = connectOrder.getAndIncrement();
                        if (order == 0) {
                            conn0Ref.set(connection);
                            conn0Connected.countDown();
                        } else if (order == 1) {
                            connARef.set(connection);
                            connAConnected.countDown();
                        } else if (order == 2) {
                            connBRef.set(connection);
                            connBConnected.countDown();
                        }
                    }

                    @Override
                    public void onRead(HookedConnection connection) throws IOException {
                        while (connection.read(drainBuf, 0, drainBuf.length, this) > 0) {
                            // drain greeting bytes
                        }
                    }

                    @Override
                    public void onDisconnect(HookedConnection connection) {
                        if (connection == conn0Ref.get()) {
                            conn0Disconnected.countDown();
                        }
                    }
                };
            }
        };

        server.setIoThreadsCount(1);
        server.start();
        server.waitTillStarted();

        Socket socket0 = null;
        Socket socketA = null;
        Socket socketB = null;
        try {
            socket0 = preBoundSocket();
            connectAndGreet(socket0, port, "0");
            Assert.assertTrue("conn0 did not connect", conn0Connected.await(5, TimeUnit.SECONDS));
            HookedConnection conn0 = conn0Ref.get();
            int fdX = conn0.fd;

            // Pre-bind client sockets before closing conn0 so client-side fds do not steal fdX
            socketA = preBoundSocket();
            socketB = preBoundSocket();

            conn0.doubleCloseHookEnabled = true;
            Thread closer1 = new Thread(conn0::close, "closer-1");
            Thread closer2 = new Thread(conn0::close, "closer-2");
            closer1.start();
            closer2.start();

            Assert.assertTrue("conn0 did not disconnect", conn0Disconnected.await(5, TimeUnit.SECONDS));
            // On fixed code closer-2 will not enter setIsAlive(false), so this timeout is expected
            conn0.t2PausedBeforeClose.await(500, TimeUnit.MILLISECONDS);

            connectAndGreet(socketA, port, "A");
            Assert.assertTrue("connA did not connect", connAConnected.await(5, TimeUnit.SECONDS));
            HookedConnection connA = connARef.get();
            Assert.assertEquals("Expected connA to reuse fdX", fdX, connA.fd);

            conn0.releaseT2Close.countDown();
            closer1.join(5000);
            closer2.join(5000);

            connectAndGreet(socketB, port, "B");
            Assert.assertTrue("connB did not connect", connBConnected.await(5, TimeUnit.SECONDS));
            HookedConnection connB = connBRef.get();

            final int messageCount = 20;
            WorkerThread writer = new WorkerThread(() -> {
                ByteBufferProvider provider = ByteBufferProvider.current();
                for (int i = 0; i < messageCount; i++) {
                    byte[] payload = ("FOR_A_" + i + "\n").getBytes(StandardCharsets.UTF_8);
                    connA.write(payload, provider);
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }, "writer-A");
            writer.start();
            writer.join(5000);

            List<String> receivedByB = readAvailableLines(socketB, 500);
            Assert.assertTrue(
                    "Cross-connection multi-message leak! Client B (fd=" + connB.fd
                            + ", connA.fd=" + connA.fd
                            + ", connA.alive=" + connA.isAlive()
                            + ") received " + receivedByB.size()
                            + " messages meant for Client A: " + receivedByB,
                    receivedByB.isEmpty()
            );
        } finally {
            HookedConnection conn0 = conn0Ref.get();
            if (conn0 != null) {
                conn0.releaseT2Close.countDown();
            }
            closeQuietly(socket0);
            closeQuietly(socketA);
            closeQuietly(socketB);
            server.close();
        }
    }

    @Test
    public void testStaleEventNullConnectionDoesNotHijackLiveFd() throws Exception {
        Assume.assumeTrue("Requires Linux epoll native library", EpollCore.SUPPORTED);

        int port = findFreePort();
        AtomicInteger connectOrder = new AtomicInteger();
        AtomicReference<IOThread<Connection>> ioThreadRef = new AtomicReference<>();
        AtomicReference<Connection> connARef = new AtomicReference<>();
        AtomicReference<Connection> connBRef = new AtomicReference<>();
        CountDownLatch connAConnected = new CountDownLatch(1);
        CountDownLatch connBConnected = new CountDownLatch(1);

        EpollServer<Connection> server = new EpollServer<Connection>("127.0.0.1", port) {
            @Override
            protected IOThread<Connection> createIOThread(int number, int divider) {
                IOThread<Connection> ioThread = new IOThread<Connection>(number, divider) {
                    private final byte[] drainBuf = new byte[1024];

                    @Override
                    public void onConnect(Connection connection) {
                        int order = connectOrder.getAndIncrement();
                        if (order == 0) {
                            connARef.set(connection);
                            connAConnected.countDown();
                        } else if (order == 1) {
                            connBRef.set(connection);
                            connBConnected.countDown();
                        }
                    }

                    @Override
                    public void onRead(Connection connection) throws IOException {
                        while (connection.read(drainBuf, 0, drainBuf.length, this) > 0) {
                            // drain greeting bytes
                        }
                    }
                };
                ioThreadRef.set(ioThread);
                return ioThread;
            }
        };

        server.setIoThreadsCount(1);
        server.start();
        server.waitTillStarted();

        Socket socketA = null;
        Socket socketB = null;
        try {
            socketA = preBoundSocket();
            connectAndGreet(socketA, port, "A");
            Assert.assertTrue("connA did not connect", connAConnected.await(5, TimeUnit.SECONDS));
            Connection connA = connARef.get();
            int fdX = connA.fd;

            // Pre-bind client socket B before triggering stale handleEvent
            socketB = preBoundSocket();

            IOThread<Connection> ioThread = ioThreadRef.get();
            int index = fdX / ioThread.divider;
            ioThread.connections[index] = null;
            ioThread.newConnections.remove(fdX);

            long now = System.nanoTime() * 1000;
            ioThread.handleEvent(fdX, 1, now, now - 1_000_000_000_000L);

            connectAndGreet(socketB, port, "B");
            Assert.assertTrue("connB did not connect", connBConnected.await(5, TimeUnit.SECONDS));
            Connection connB = connBRef.get();

            final int messageCount = 20;
            WorkerThread writer = new WorkerThread(() -> {
                ByteBufferProvider provider = ByteBufferProvider.current();
                for (int i = 0; i < messageCount; i++) {
                    byte[] payload = ("FOR_A_" + i + "\n").getBytes(StandardCharsets.UTF_8);
                    connA.write(payload, provider);
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }, "writer-A");
            writer.start();
            writer.join(5000);

            List<String> receivedByB = readAvailableLines(socketB, 500);
            Assert.assertTrue(
                    "Stale handleEvent raw close(fd) hijacked live fd! Client B (fd=" + connB.fd
                            + ", connA.fd=" + connA.fd
                            + ", connA.alive=" + connA.isAlive()
                            + ") received " + receivedByB.size()
                            + " messages meant for Client A: " + receivedByB,
                    receivedByB.isEmpty()
            );
        } finally {
            closeQuietly(socketA);
            closeQuietly(socketB);
            server.close();
        }
    }

    @Test
    public void testGetConnectionPromotesNewConnectionOverDeadSlot() throws Exception {
        Assume.assumeTrue("Requires Linux epoll native library", EpollCore.SUPPORTED);

        int port = findFreePort();
        AtomicReference<IOThread<Connection>> ioThreadRef = new AtomicReference<>();
        EpollServer<Connection> server = new EpollServer<Connection>("127.0.0.1", port) {
            @Override
            protected IOThread<Connection> createIOThread(int number, int divider) {
                IOThread<Connection> ioThread = new IOThread<Connection>(number, divider);
                ioThreadRef.set(ioThread);
                return ioThread;
            }
        };

        server.setIoThreadsCount(1);
        server.start();
        server.waitTillStarted();
        try {
            IOThread<Connection> ioThread = ioThreadRef.get();
            Connection deadConn = new Connection(42, 0, 1000);
            deadConn.setIsAlive(false);
            ioThread.putIntoConnections(deadConn);

            Connection liveConn = new Connection(42, 0, 2000);
            ioThread.newConnections.put(42, liveConn);

            Connection resolved = ioThread.getConnection(42);
            Assert.assertSame("Expected liveConn to be promoted over dead slot", liveConn, resolved);
            Assert.assertSame("Expected connections array slot to hold liveConn",
                    liveConn, ioThread.connections[42 / ioThread.divider]);
            Assert.assertNull("Expected newConnections entry to be removed", ioThread.newConnections.get(42));
        } finally {
            server.close();
        }
    }

    @Test
    public void testConcurrentCloseAndTimeoutsDoNotThrowCME() throws Exception {
        Assume.assumeTrue("Requires Linux epoll native library", EpollCore.SUPPORTED);

        int port = findFreePort();
        ConcurrentLinkedQueue<Connection> activeConnections = new ConcurrentLinkedQueue<>();
        AtomicReference<Throwable> unexpectedError = new AtomicReference<>();
        AtomicBoolean running = new AtomicBoolean(true);

        EpollServer<Connection> server = new EpollServer<Connection>("127.0.0.1", port) {
            @Override
            protected IOThread<Connection> createIOThread(int number, int divider) {
                IOThread<Connection> ioThread = new IOThread<Connection>(number, divider) {
                    private final byte[] drainBuf = new byte[1024];

                    @Override
                    public void onConnect(Connection connection) {
                        activeConnections.add(connection);
                    }

                    @Override
                    public void onRead(Connection connection) throws IOException {
                        while (connection.read(drainBuf, 0, drainBuf.length, this) > 0) {
                            // drain greeting bytes
                        }
                    }

                    @Override
                    public void onDisconnect(Connection connection) {
                        activeConnections.remove(connection);
                    }

                    @Override
                    public void onError(Connection connection, Exception e) {
                        unexpectedError.compareAndSet(null, e);
                    }
                };
                ioThread.setUncaughtExceptionHandler((t, e) -> unexpectedError.compareAndSet(null, e));
                return ioThread;
            }
        };

        server.setTTL(50);
        server.setIoThreadsCount(1);
        server.start();
        server.waitTillStarted();

        ConcurrentLinkedQueue<Socket> openedSockets = new ConcurrentLinkedQueue<>();
        List<Thread> threads = new ArrayList<>();
        try {
            // 4 client threads connecting and greeting 20 sockets each
            for (int c = 0; c < 4; c++) {
                final int clientIdx = c;
                Thread client = new Thread(() -> {
                    for (int i = 0; i < 20 && running.get(); i++) {
                        try {
                            Socket s = new Socket();
                            s.setTcpNoDelay(true);
                            s.connect(new InetSocketAddress("127.0.0.1", port), 2000);
                            openedSockets.add(s);
                            s.getOutputStream().write(("c" + clientIdx + "-" + i + "\n").getBytes(StandardCharsets.UTF_8));
                            s.getOutputStream().flush();
                            Thread.sleep(ThreadLocalRandom.current().nextInt(5, 25));
                        } catch (Exception ignored) {
                        }
                    }
                }, "timeout-client-" + c);
                threads.add(client);
                client.start();
            }

            // 2 closer threads racing with IOThread.handleTimeOuts()
            for (int k = 0; k < 2; k++) {
                Thread closer = new Thread(() -> {
                    while (running.get()) {
                        Connection conn = activeConnections.poll();
                        if (conn != null) {
                            conn.close();
                        } else {
                            try {
                                Thread.sleep(5);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }
                }, "timeout-closer-" + k);
                threads.add(closer);
                closer.start();
            }

            Thread.sleep(1500);
            running.set(false);

            for (Thread t : threads) {
                t.join(5000);
            }

            Assert.assertNull("Unexpected error during concurrent close and timeouts: " + unexpectedError.get(),
                    unexpectedError.get());
        } finally {
            running.set(false);
            Socket s;
            while ((s = openedSockets.poll()) != null) {
                closeQuietly(s);
            }
            server.close();
        }
    }

    @Test
    public void testWriteAfterCloseDoesNotLeakToReusedFdDeterministic() throws Exception {
        Assume.assumeTrue("Requires Linux epoll native library", EpollCore.SUPPORTED);

        int port = findFreePort();
        AtomicInteger connectOrder = new AtomicInteger();
        AtomicReference<Connection> connARef = new AtomicReference<>();
        AtomicReference<Connection> connBRef = new AtomicReference<>();
        CountDownLatch connAConnected = new CountDownLatch(1);
        CountDownLatch connBConnected = new CountDownLatch(1);
        CountDownLatch connADisconnected = new CountDownLatch(1);
        CountDownLatch enteredActualWrite = new CountDownLatch(1);
        CountDownLatch proceedToNativeWrite = new CountDownLatch(1);

        EpollServer<Connection> server = new EpollServer<Connection>("127.0.0.1", port) {
            @Override
            protected IOThread<Connection> createIOThread(int number, int divider) {
                return new IOThread<Connection>(number, divider) {
                    private final byte[] drainBuf = new byte[1024];

                    @Override
                    public void onConnect(Connection connection) {
                        int order = connectOrder.getAndIncrement();
                        if (order == 0) {
                            connARef.set(connection);
                            connAConnected.countDown();
                        } else if (order == 1) {
                            connBRef.set(connection);
                            connBConnected.countDown();
                        }
                    }

                    @Override
                    public void onRead(Connection connection) throws IOException {
                        while (connection.read(drainBuf, 0, drainBuf.length, this) > 0) {
                            // drain greeting bytes
                        }
                    }

                    @Override
                    public void onDisconnect(Connection connection) {
                        if (connection == connARef.get()) {
                            connADisconnected.countDown();
                        }
                    }
                };
            }
        };

        server.setIoThreadsCount(1);
        server.start();
        server.waitTillStarted();

        Socket socketA = null;
        Socket socketB = null;
        try {
            socketA = preBoundSocket();
            connectAndGreet(socketA, port, "A");
            Assert.assertTrue("connA did not connect", connAConnected.await(5, TimeUnit.SECONDS));
            Connection connA = connARef.get();
            int fdA = connA.fd;

            // Pre-bind socketB before closing connA so client-side fd does not steal fdA
            socketB = preBoundSocket();

            ReadableByteArray blockingReadableForA = new ReadableByteArray("FOR_CLIENT_A\n".getBytes(StandardCharsets.UTF_8)) {
                @Override
                public int read(ByteBuffer byteBuffer) {
                    int r = super.read(byteBuffer);
                    enteredActualWrite.countDown();
                    try {
                        proceedToNativeWrite.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return r;
                }
            };

            WorkerThread writer = new WorkerThread(() -> {
                connA.write(blockingReadableForA, ByteBufferProvider.current());
            }, "toctou-writer-A");
            writer.start();

            Assert.assertTrue("Writer did not enter actualWrite()", enteredActualWrite.await(5, TimeUnit.SECONDS));

            connA.close();
            Assert.assertTrue("connA did not disconnect", connADisconnected.await(5, TimeUnit.SECONDS));

            connectAndGreet(socketB, port, "B");
            Assert.assertTrue("connB did not connect", connBConnected.await(5, TimeUnit.SECONDS));
            Connection connB = connBRef.get();
            Assert.assertEquals("Expected connB to reuse fdA", fdA, connB.fd);

            proceedToNativeWrite.countDown();
            writer.join(5000);

            List<String> receivedByB = readAvailableLines(socketB, 300);
            Assert.assertTrue(
                    "Cross-connection FD-reuse leak! Client B (fd=" + connB.fd
                            + ") received Client A's payload: " + receivedByB,
                    receivedByB.isEmpty()
            );
        } finally {
            proceedToNativeWrite.countDown();
            closeQuietly(socketA);
            closeQuietly(socketB);
            server.close();
        }
    }

    @Test
    public void testCloseDoesNotRecycleReadableDuringActualWrite() throws Exception {
        Assume.assumeTrue("Requires Linux epoll native library", EpollCore.SUPPORTED);

        int port = findFreePort();
        AtomicReference<Connection> connARef = new AtomicReference<>();
        CountDownLatch connAConnected = new CountDownLatch(1);
        CountDownLatch connADisconnected = new CountDownLatch(1);
        CountDownLatch enteredRead = new CountDownLatch(1);
        CountDownLatch allowReadFinish = new CountDownLatch(1);

        EpollServer<Connection> server = new EpollServer<Connection>("127.0.0.1", port) {
            @Override
            protected IOThread<Connection> createIOThread(int number, int divider) {
                return new IOThread<Connection>(number, divider) {
                    private final byte[] drainBuf = new byte[1024];

                    @Override
                    public void onConnect(Connection connection) {
                        connARef.set(connection);
                        connAConnected.countDown();
                    }

                    @Override
                    public void onRead(Connection connection) throws IOException {
                        while (connection.read(drainBuf, 0, drainBuf.length, this) > 0) {
                            // drain greeting bytes
                        }
                    }

                    @Override
                    public void onDisconnect(Connection connection) {
                        connADisconnected.countDown();
                    }
                };
            }
        };

        server.setIoThreadsCount(1);
        server.start();
        server.waitTillStarted();

        Socket socketA = null;
        try {
            socketA = preBoundSocket();
            connectAndGreet(socketA, port, "A");
            Assert.assertTrue("connA did not connect", connAConnected.await(5, TimeUnit.SECONDS));
            Connection connA = connARef.get();

            // Match HttpConnection: ensure sending queue exists so write() enqueues the ReadableData
            connA.safeCreateQueueIfNotExists();

            AtomicBoolean inRead = new AtomicBoolean(false);
            AtomicBoolean closedDuringRead = new AtomicBoolean(false);
            AtomicInteger closeCount = new AtomicInteger();

            ReadableByteArray trackedReadable = new ReadableByteArray("PAYLOAD_FOR_CLOSE_RACE\n".getBytes(StandardCharsets.UTF_8)) {
                @Override
                public int read(ByteBuffer byteBuffer) {
                    inRead.set(true);
                    try {
                        int r = super.read(byteBuffer);
                        enteredRead.countDown();
                        allowReadFinish.await(5, TimeUnit.SECONDS);
                        return r;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return 0;
                    } finally {
                        inRead.set(false);
                    }
                }

                @Override
                public void close() {
                    closeCount.incrementAndGet();
                    if (inRead.get()) {
                        closedDuringRead.set(true);
                    }
                }
            };

            WorkerThread writer = new WorkerThread(() -> {
                connA.write(trackedReadable, ByteBufferProvider.current());
            }, "buffer-race-writer");
            writer.start();

            Assert.assertTrue("Writer did not enter ReadableData.read()", enteredRead.await(5, TimeUnit.SECONDS));

            connA.close();
            Thread.sleep(50);
            allowReadFinish.countDown();

            writer.join(5000);
            Assert.assertTrue("connA did not disconnect", connADisconnected.await(5, TimeUnit.SECONDS));

            Assert.assertFalse("ReadableData.close() was invoked concurrently while actualWrite() was reading it!",
                    closedDuringRead.get());
            Assert.assertEquals("ReadableData.close() should be called exactly once", 1, closeCount.get());
        } finally {
            allowReadFinish.countDown();
            closeQuietly(socketA);
            server.close();
        }
    }

    static class TaggedConnection extends Connection {
        volatile String clientId;
        final StringBuilder idBuf = new StringBuilder();
        final AtomicLong seq = new AtomicLong();

        TaggedConnection(int fd, int ip, int port) {
            super(fd, ip, port);
        }
    }

    @Test
    public void testConcurrentBroadcastAndReconnectNoCrossDelivery() throws Exception {
        Assume.assumeTrue("Requires Linux epoll native library", EpollCore.SUPPORTED);

        final int durationSeconds = Integer.getInteger("epoll.stress.seconds", 4);
        final int port = findFreePort();
        final StringBuilder padBuilder = new StringBuilder(2048);
        for (int i = 0; i < 2048; i++) {
            padBuilder.append('p');
        }
        final String padding2KB = padBuilder.toString();

        final ConcurrentHashMap<String, TaggedConnection> activeConnections = new ConcurrentHashMap<>();
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicLong clientIdSeq = new AtomicLong();
        final AtomicLong verifiedMessages = new AtomicLong();
        final AtomicInteger crossDeliveries = new AtomicInteger();
        final AtomicReference<String> firstViolation = new AtomicReference<>();

        EpollServer<TaggedConnection> server = new EpollServer<TaggedConnection>("127.0.0.1", port) {
            @Override
            protected TaggedConnection createConnection(int fd, int ip, int port) {
                return new TaggedConnection(fd, ip, port);
            }

            @Override
            protected IOThread<TaggedConnection> createIOThread(int number, int divider) {
                return new IOThread<TaggedConnection>(number, divider) {
                    private final byte[] readBuf = new byte[1024];

                    @Override
                    public void onRead(TaggedConnection connection) throws IOException {
                        int r;
                        while ((r = connection.read(readBuf, 0, readBuf.length, this)) > 0) {
                            if (connection.clientId == null) {
                                synchronized (connection.idBuf) {
                                    for (int i = 0; i < r; i++) {
                                        char ch = (char) readBuf[i];
                                        if (ch == '\n') {
                                            String id = connection.idBuf.toString().trim();
                                            if (!id.isEmpty()) {
                                                connection.clientId = id;
                                                activeConnections.put(id, connection);
                                            }
                                            break;
                                        }
                                        connection.idBuf.append(ch);
                                    }
                                }
                            }
                        }
                    }

                    @Override
                    public void onDisconnect(TaggedConnection connection) {
                        String id = connection.clientId;
                        if (id != null) {
                            activeConnections.remove(id, connection);
                        }
                    }
                };
            }
        };

        server.setIoThreadsCount(4);
        server.start();
        server.waitTillStarted();

        List<Thread> threads = new ArrayList<>();
        try {
            // 8 broadcaster WorkerThreads
            for (int b = 0; b < 8; b++) {
                Thread broadcaster = new WorkerThread(() -> {
                    ByteBufferProvider provider = ByteBufferProvider.current();
                    while (running.get()) {
                        boolean any = false;
                        for (TaggedConnection conn : activeConnections.values()) {
                            if (!running.get()) {
                                break;
                            }
                            String id = conn.clientId;
                            if (id == null) {
                                continue;
                            }
                            any = true;
                            byte[] payload = ("MSG:" + id + ":" + conn.seq.incrementAndGet() + ":" + padding2KB + "\n")
                                    .getBytes(StandardCharsets.UTF_8);
                            conn.write(payload, provider);
                        }
                        if (!any) {
                            try {
                                Thread.sleep(2);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }
                }, "stress-broadcaster-" + b);
                broadcaster.setDaemon(true);
                threads.add(broadcaster);
                broadcaster.start();
            }

            // 1 off-thread server closer
            Thread serverCloser = new Thread(() -> {
                while (running.get()) {
                    try {
                        Thread.sleep(15);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    List<TaggedConnection> snapshot = new ArrayList<>(activeConnections.values());
                    if (!snapshot.isEmpty()) {
                        TaggedConnection victim = snapshot.get(ThreadLocalRandom.current().nextInt(snapshot.size()));
                        victim.close();
                    }
                }
            }, "stress-server-closer");
            serverCloser.setDaemon(true);
            threads.add(serverCloser);
            serverCloser.start();

            // 20 client churn threads
            for (int c = 0; c < 20; c++) {
                final int threadIdx = c;
                Thread client = new Thread(() -> {
                    while (running.get()) {
                        String myClientId = "c" + threadIdx + "-" + clientIdSeq.incrementAndGet();
                        String expectedPrefix = "MSG:" + myClientId + ":";
                        Socket socket = null;
                        try {
                            socket = new Socket();
                            socket.setTcpNoDelay(true);
                            socket.setSoTimeout(50);
                            socket.connect(new InetSocketAddress("127.0.0.1", port), 1000);
                            socket.getOutputStream().write((myClientId + "\n").getBytes(StandardCharsets.UTF_8));
                            socket.getOutputStream().flush();

                            BufferedReader reader = new BufferedReader(
                                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)
                            );
                            long deadline = System.currentTimeMillis() + ThreadLocalRandom.current().nextInt(10, 41);
                            while (running.get() && System.currentTimeMillis() < deadline) {
                                try {
                                    String line = reader.readLine();
                                    if (line == null) {
                                        break;
                                    }
                                    if (line.startsWith(expectedPrefix)) {
                                        verifiedMessages.incrementAndGet();
                                    } else {
                                        crossDeliveries.incrementAndGet();
                                        String snippet = line.substring(0, Math.min(line.length(), 120));
                                        firstViolation.compareAndSet(null,
                                                "Client " + myClientId + " received wrong line: " + snippet);
                                    }
                                } catch (SocketTimeoutException ignored) {
                                }
                            }
                        } catch (IOException ignored) {
                        } finally {
                            closeQuietly(socket);
                        }
                    }
                }, "stress-client-" + c);
                client.setDaemon(true);
                threads.add(client);
                client.start();
            }

            Thread.sleep(durationSeconds * 1000L);
            running.set(false);

            for (Thread t : threads) {
                t.join(5000);
            }

            System.out.println("epoll stress summary: durationSeconds=" + durationSeconds
                    + ", verifiedMessages=" + verifiedMessages.get()
                    + ", crossDeliveries=" + crossDeliveries.get()
                    + ", firstViolation=" + firstViolation.get());

            Assert.assertTrue("Expected verified messages > 0", verifiedMessages.get() > 0);
            Assert.assertEquals("Cross-connection delivery detected! " + firstViolation.get(),
                    0, crossDeliveries.get());
        } finally {
            running.set(false);
            server.close();
        }
    }

    @Test
    public void testOffThreadCloseWakesUpIOThreadImmediately() throws Exception {
        Assume.assumeTrue("Requires Linux epoll native library", EpollCore.SUPPORTED);

        final int port = findFreePort();
        final AtomicReference<Connection> connRef = new AtomicReference<>();
        final AtomicReference<CountDownLatch> connectedLatchRef = new AtomicReference<>();
        final AtomicReference<CountDownLatch> disconnectedLatchRef = new AtomicReference<>();

        EpollServer<Connection> server = new EpollServer<Connection>("127.0.0.1", port) {
            @Override
            protected IOThread<Connection> createIOThread(int number, int divider) {
                return new IOThread<Connection>(number, divider) {
                    @Override
                    public void onConnect(Connection connection) {
                        connRef.set(connection);
                        CountDownLatch latch = connectedLatchRef.get();
                        if (latch != null) {
                            latch.countDown();
                        }
                    }

                    @Override
                    public void onDisconnect(Connection connection) {
                        CountDownLatch latch = disconnectedLatchRef.get();
                        if (latch != null) {
                            latch.countDown();
                        }
                    }
                };
            }
        };

        server.setIoThreadsCount(1);
        server.start();
        server.waitTillStarted();

        try {
            final int iterations = 5;
            StringBuilder latencies = new StringBuilder();
            long totalMs = 0;

            for (int i = 0; i < iterations; i++) {
                CountDownLatch connected = new CountDownLatch(1);
                CountDownLatch disconnected = new CountDownLatch(1);
                connectedLatchRef.set(connected);
                disconnectedLatchRef.set(disconnected);
                connRef.set(null);

                Socket socket = new Socket();
                try {
                    socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
                    Assert.assertTrue("Connection did not attach on iteration " + i,
                            connected.await(5, TimeUnit.SECONDS));
                    Connection conn = connRef.get();
                    Assert.assertNotNull(conn);

                    // Ensure IOThread is completely idle inside waitForEvents(100)
                    Thread.sleep(130);

                    long startNanos = System.nanoTime();
                    conn.close();
                    Assert.assertTrue("onDisconnect did not fire on iteration " + i,
                            disconnected.await(5, TimeUnit.SECONDS));
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                    totalMs += elapsedMs;
                    if (i > 0) {
                        latencies.append(", ");
                    }
                    latencies.append(elapsedMs).append("ms");
                } finally {
                    closeQuietly(socket);
                }
            }

            System.out.println("off-thread close wakeup latencies: [" + latencies + "], total=" + totalMs + "ms");
            Assert.assertTrue(
                    "Off-thread close did not wake IOThread immediately! totalMs=" + totalMs + " [" + latencies + "]",
                    totalMs < 150
            );
        } finally {
            server.close();
        }
    }

    @Test
    public void testWriteDuringMarkClosingDoesNotInvokeFalseOnComplete() throws Exception {
        Assume.assumeTrue("Requires Linux epoll native library", EpollCore.SUPPORTED);

        final int port = findFreePort();
        final CountDownLatch connected = new CountDownLatch(1);
        final CountDownLatch disconnected = new CountDownLatch(1);
        final CountDownLatch enteredRead = new CountDownLatch(1);
        final CountDownLatch proceedToWrite = new CountDownLatch(1);
        final CountDownLatch enteredSetIsAlive = new CountDownLatch(1);
        final CountDownLatch releaseSetIsAlive = new CountDownLatch(1);
        final AtomicBoolean onWriteDataCalled = new AtomicBoolean(false);
        final AtomicBoolean onCompleteCalled = new AtomicBoolean(false);
        final AtomicInteger closeCount = new AtomicInteger();

        class ClosingWindowConnection extends Connection {
            ClosingWindowConnection(int fd, int ip, int port) {
                super(fd, ip, port);
            }

            @Override
            protected void setIsAlive(boolean isAlive) {
                if (!isAlive) {
                    enteredSetIsAlive.countDown();
                    try {
                        releaseSetIsAlive.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                super.setIsAlive(isAlive);
            }

            @Override
            public void onWriteData(ReadableData readable, boolean hasMore) {
                onWriteDataCalled.set(true);
            }
        }

        final AtomicReference<ClosingWindowConnection> connRef = new AtomicReference<>();

        EpollServer<ClosingWindowConnection> server = new EpollServer<ClosingWindowConnection>("127.0.0.1", port) {
            @Override
            protected ClosingWindowConnection createConnection(int fd, int ip, int port) {
                return new ClosingWindowConnection(fd, ip, port);
            }

            @Override
            protected IOThread<ClosingWindowConnection> createIOThread(int number, int divider) {
                return new IOThread<ClosingWindowConnection>(number, divider) {
                    @Override
                    public void onConnect(ClosingWindowConnection connection) {
                        connRef.set(connection);
                        connected.countDown();
                    }

                    @Override
                    public void onDisconnect(ClosingWindowConnection connection) {
                        disconnected.countDown();
                    }
                };
            }
        };

        server.setIoThreadsCount(1);
        server.start();
        server.waitTillStarted();

        Socket socket = null;
        try {
            socket = preBoundSocket();
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
            Assert.assertTrue("Connection did not attach", connected.await(5, TimeUnit.SECONDS));
            ClosingWindowConnection conn = connRef.get();
            Assert.assertNotNull(conn);

            ReadableByteArray smallReadable = new ReadableByteArray("SMALL_FRAME\n".getBytes(StandardCharsets.UTF_8)) {
                @Override
                public int read(ByteBuffer byteBuffer) {
                    int r = super.read(byteBuffer);
                    enteredRead.countDown();
                    try {
                        proceedToWrite.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return r;
                }

                @Override
                public void onComplete() {
                    onCompleteCalled.set(true);
                }

                @Override
                public void close() {
                    closeCount.incrementAndGet();
                }
            };

            WorkerThread writer = new WorkerThread(() -> {
                conn.write(smallReadable, ByteBufferProvider.current());
            }, "mark-closing-writer");
            writer.start();

            Assert.assertTrue("Writer did not enter ReadableData.read()", enteredRead.await(5, TimeUnit.SECONDS));

            Thread closer = new Thread(conn::close, "mark-closing-closer");
            closer.start();

            Assert.assertTrue("Closer did not enter setIsAlive(false)", enteredSetIsAlive.await(5, TimeUnit.SECONDS));
            // Sanity check: we are inside the exact markClosing() -> setIsAlive(false) window
            Assert.assertTrue("Expected conn.isAlive() to still be true inside paused setIsAlive(false)", conn.isAlive());
            Assert.assertTrue("Expected fdState < 0 after markClosing()", conn.fdState.get() < 0);

            proceedToWrite.countDown();
            writer.join(5000);
            Assert.assertFalse("Writer thread hung", writer.isAlive());

            releaseSetIsAlive.countDown();
            closer.join(5000);
            Assert.assertTrue("conn did not disconnect", disconnected.await(5, TimeUnit.SECONDS));

            Assert.assertFalse("False onComplete() invoked for unsent data during markClosing()!", onCompleteCalled.get());
            Assert.assertFalse("False onWriteData() invoked for unsent data during markClosing()!", onWriteDataCalled.get());
            Assert.assertEquals("ReadableData.close() should be called exactly once", 1, closeCount.get());
            Assert.assertTrue("Expected unread(r) to restore remaining bytes", smallReadable.remains() > 0);
        } finally {
            proceedToWrite.countDown();
            releaseSetIsAlive.countDown();
            closeQuietly(socket);
            server.close();
        }
    }
}

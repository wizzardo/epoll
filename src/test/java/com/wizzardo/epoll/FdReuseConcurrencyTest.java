package com.wizzardo.epoll;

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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
}

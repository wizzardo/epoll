package com.wizzardo.epoll;

import java.io.IOException;
import java.lang.reflect.Array;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentSkipListMap;

import static com.wizzardo.epoll.Utils.readInt;

/**
 * @author: wizzardo
 * Date: 6/25/14
 */
public class IOThread<T extends Connection> extends EpollCore<T> {
    protected final int number;
    protected final int divider;
    protected T[] connections = (T[]) new Connection[1000];
    protected Map<Integer, T> newConnections = new ConcurrentHashMap<Integer, T>();
    protected ConcurrentSkipListMap<Long, T> timeouts = new ConcurrentSkipListMap<Long, T>();
    protected Queue<T> closingConnections = new ConcurrentLinkedQueue<>();

    public IOThread(int number, int divider) {
        this.number = number;
        this.divider = divider;
        setName("IOThread-" + number);
    }

    @Override
    public void run() {
        byte[] events = new byte[this.events.capacity()];
//        System.out.println("start new ioThread");

        long prev = System.nanoTime();
        while (running) {
            this.events.position(0);
            long now = System.nanoTime() * 1000;
            long nowMinusSecond = now - 1_000_000_000_000L;// 1 sec
            int r = waitForEvents(100);
            resetWakeup();
//                System.out.println("events length: "+r);
            this.events.limit(r);
            this.events.get(events, 0, r);
            int i = 0;
            while (i < r) {
                int event = events[i];
                int fd = readInt(events, i + 1);
//                    System.out.println("event on fd " + fd + ": " + event);
                now = handleEvent(fd, event, now, nowMinusSecond);
                i += 5;
            }

            if (nowMinusSecond > prev) {
                handleTimeOuts(now);
                prev = now;
            }

            handleClosingConnections();
        }
        handleClosingConnections();
        stopScope();
    }

    protected long handleEvent(int fd, int event, long now, long eventTimeoutThreshold) {
        T connection = getConnection(fd);
        if (connection == null || !connection.isAlive()) {
//            if (event != 3)
//                System.out.println("connection == null for fd " + fd + " and event " + event);
//            detach(scope, fd);
//            close(fd);
            return now;
        }

        try {
            if (connection.getLastEvent() == 0) {
                onAttach(connection);
            }
            if (event == 1) {
                connection.readyToRead = true;
                onRead(connection);
            } else if (event == 4) {
                onWrite(connection);
            } else if (event == 5) {
                onWrite(connection);
                connection.readyToRead = true;
                onRead(connection);
            } else if (event == 3) {
                if (connection.clientMode)
                    onRead(connection);

                connection.close();
                return now;
            } else
                throw new IllegalStateException("this thread only for read/write/close events, event: " + event);
        } catch (Exception e) {
            try {
                onError(connection, e);
            } catch (IOException ignored) {
            }
        }

        if (!connection.isAlive())
            return now;

        if (connection.getLastEvent() > eventTimeoutThreshold)
            return now;

        long key = connection.setLastEvent(now);
//                System.out.println("update timeout for " + connection + " set " + now + " at " + System.currentTimeMillis());
        timeouts.remove(key, connection);
        timeouts.put(now++, connection);
        return now;
    }

    protected void handleTimeOuts(long eventTime) {
        eventTime -= ttl * 1_000_000_000L;
        T connection;
        Map.Entry<Long, T> entry;

        Iterator<Map.Entry<Long, T>> iterator = timeouts.entrySet().iterator();
        while (iterator.hasNext()) {
            entry = iterator.next();
            if (entry.getKey() > eventTime)
                break;

            iterator.remove();
            connection = entry.getValue();
            if (connection.isAlive() && connection.isInvalid(eventTime)) {
                connection.close();
            }
        }
    }

    protected void handleClosingConnections() {
        T connection;
        while ((connection = closingConnections.poll()) != null) {
            doClose(connection);
        }
    }

    protected void doClose(T connection) {
        connection.awaitFdIdle();

        int fd = connection.fd;
        if (fd < 0)
            return;

        if (connection.isAlive()) {
            connection.setIsAlive(false);
        }

        if (connection.ssl != 0) {
            EpollSSL.closeSSL(connection.ssl);
            connection.ssl = 0;
        }

        try {
            deleteConnection(connection);
        } catch (Exception e) {
            e.printStackTrace();
        }

        timeouts.remove(connection.getLastEvent(), connection);
        detach(scope, fd);
        close(fd);
        connection.fd = -1;

        connection.drainSending();

        try {
            onDisconnect(connection);
        } catch (Exception e) {
            try {
                onError(connection, e);
            } catch (IOException ignored) {
            }
        }
    }

    protected T getConnection(int fd) {
        T t;
        int index = fd / divider;
        if (index >= connections.length || (t = connections[index]) == null || !t.isAlive()) {
            t = newConnections.remove(fd);
            if (t != null)
                putIntoConnections(t);
        }
        return t;
    }

    private T deleteConnection(T connection) {
        int fd = connection.fd;
        if (fd < 0)
            return null;

        T removed = null;
        int index = fd / divider;
        if (index < connections.length && connections[index] == connection) {
            connections[index] = null;
            removed = connection;
        }
        newConnections.remove(fd, connection);
        return removed;
    }

    protected void putIntoConnections(T connection) {
        int index = connection.fd / divider;
        if (connections.length <= index) {
            int length = Math.max(index * 3 / 2, 16);
            T[] array = (T[]) Array.newInstance(connection.getClass(), length);
            System.arraycopy(connections, 0, array, 0, connections.length);
            connections = array;
        }
        connections[index] = connection;
    }

    protected void putConnection(T connection) {
        newConnections.put(connection.fd, connection);
        connection.setIOThread(this);
        if (!attach(scope, connection.fd)) {
            newConnections.remove(connection.fd, connection);
            connection.close();
        }
    }

    void close(T connection) {
        if (!connection.isAlive() && connection.closeQueued.get())
            return;

        connection.markClosing();
        if (connection.isAlive()) {
            synchronized (connection) {
                if (connection.isAlive()) {
                    connection.setIsAlive(false);
                }
            }
        }

        if (connection.closeQueued.compareAndSet(false, true)) {
            closingConnections.add(connection);
            wakeup();
        }
    }

    protected void onAttach(T connection) {
        try {
            onConnect(connection);
        } catch (Exception e) {
            try {
                onError(connection, e);
            } catch (IOException ignored) {
            }
        }
    }

    public void onError(T connection, Exception e) throws IOException {
        connection.onError(this, e);
    }

    public void onRead(T connection) throws IOException {
        connection.onRead(this);
    }

    public void onWrite(T connection) throws IOException {
        connection.onWrite(this);
    }

    public void onConnect(T connection) throws IOException {
        connection.onConnect(this);
    }

    public void onDisconnect(T connection) throws IOException {
        connection.onDisconnect(this);
    }

    @Override
    public void close() {
        super.close();
        if (isSecured() && sslContextPointer != 0) {
            EpollSSL.releaseSslContext(sslContextPointer);
            sslContextPointer = 0;
        }
    }

    protected int write(Connection connection, long bbPointer, int off, int len) throws IOException {
        if (isSecured() || connection.isSecured()) {
            if (!connection.prepareSSL())
                return 0;
            return EpollSSL.writeSSL(connection.fd, bbPointer, off, len, connection.ssl);
        } else
            return write(connection.fd, bbPointer, off, len);
    }

    protected int read(Connection connection, long bbPointer, int off, int len) throws IOException {
        if (isSecured() || connection.isSecured()) {
            if (!connection.prepareSSL())
                return 0;
            return EpollSSL.readSSL(connection.fd, bbPointer, off, len, connection.ssl);
        } else
            return read(connection.fd, bbPointer, off, len);
    }

    @Override
    public void loadCertificates(SslConfig sslConfig) {
        super.loadCertificates(sslConfig);
        if (isSecured()) {
            sslContextPointer = EpollSSL.initSSL();
            EpollSSL.loadCertificates(sslContextPointer, sslConfig.getCertFile(), sslConfig.getKeyFile());
        }
    }
}

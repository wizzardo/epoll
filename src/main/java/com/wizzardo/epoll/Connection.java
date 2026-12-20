package com.wizzardo.epoll;

import com.wizzardo.epoll.readable.ReadableByteArray;
import com.wizzardo.epoll.readable.ReadableData;
import com.wizzardo.tools.io.IOTools;

import java.io.*;
import java.nio.ByteBuffer;
import java.util.Deque;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * @author: wizzardo
 * Date: 1/6/14
 */
public class Connection implements Cloneable, Closeable {
    protected static final int EPOLLIN = 0x001;
    protected static final int EPOLLOUT = 0x004;

    protected static final ByteBufferProvider CLOSING_MARKER = () -> null;
    protected static final int CLOSING_BIT = Integer.MIN_VALUE;

    protected volatile int fd;
    private final int initialFd;
    protected int ip, port;
    protected volatile Deque<ReadableData> sending;
    protected volatile IOThread epoll;
    protected volatile long ssl;
    protected volatile boolean sslPrepared;
    protected volatile boolean clientMode = false;
    protected final AtomicReference<ByteBufferProvider> writer = new AtomicReference<>();
    protected final AtomicInteger fdState = new AtomicInteger(0);
    private volatile Thread closeWaiter;
    protected final AtomicBoolean closeQueued = new AtomicBoolean(false);
    protected EpollInputStream inputStream;
    protected EpollOutputStream outputStream;
    protected volatile ReadListener<Connection> readListener;
    protected volatile WriteListener<Connection> writeListener;
    protected volatile ConnectListener<Connection> connectListener;
    protected volatile DisconnectListener<Connection> disconnectListener;
    protected volatile ErrorListener<Connection> errorListener;
    private volatile int mode = 1;
    private volatile boolean alive = true;
    volatile boolean readyToRead = true;
    private String ipString;
    private volatile long lastEvent;

    public Connection(int fd, int ip, int port) {
        this.fd = fd;
        this.initialFd = fd;
        this.ip = ip;
        this.port = port;
    }

    public String getIp() {
        if (ipString == null)
            ipString = getIp(ip);
        return ipString;
    }

    void setIpString(String ip) {
        ipString = ip;
    }

    private String getIp(int ip) {
        StringBuilder sb = new StringBuilder();
        sb.append((ip >> 24) + (ip < 0 ? 256 : 0)).append(".");
        sb.append((ip & 16777215) >> 16).append(".");
        sb.append((ip & 65535) >> 8).append(".");
        sb.append(ip & 255);
        return sb.toString();
    }

    public int getPort() {
        return port;
    }

    public boolean isReadyToRead() {
        return readyToRead;
    }

    long setLastEvent(long lastEvent) {
        long last = this.lastEvent;
        this.lastEvent = lastEvent;
        return last;
    }

    long getLastEvent() {
        return lastEvent;
    }

    public boolean isAlive() {
        return alive;
    }

    protected boolean isClosingOrClosed() {
        return !isAlive() || fdState.get() < 0;
    }

    protected synchronized void setIsAlive(boolean isAlive) {
        alive = isAlive;
    }

    public boolean write(String s, ByteBufferProvider bufferProvider) {
        try {
            return write(s.getBytes("utf-8"), bufferProvider);
        } catch (UnsupportedEncodingException e) {
            throw new RuntimeException(e);
        }
    }

    public boolean write(byte[] bytes, ByteBufferProvider bufferProvider) {
        return write(bytes, 0, bytes.length, bufferProvider);
    }

    public boolean write(byte[] bytes, int offset, int length, ByteBufferProvider bufferProvider) {
        return write(new ReadableByteArray(bytes, offset, length), bufferProvider);
    }

    public boolean write(ReadableData readable, ByteBufferProvider bufferProvider) {
        if (isClosingOrClosed()) {
            IOTools.close(readable);
            return false;
        }
        if (sending == null) {
            if (writer.compareAndSet(null, bufferProvider)) {
                boolean readableClosed = false;
                try {
                    while (!readable.isComplete() && actualWrite(readable, bufferProvider)) {
                    }

                    if (isClosingOrClosed()) {
                        readableClosed = true;
                        IOTools.close(readable);
                        return false;
                    }

                    if (!readable.isComplete()) {
                        safeCreateQueueIfNotExists();
                        sending.addFirst(readable);
                        return false;
                    }

                    readableClosed = true;
                    readable.close();
                    readable.onComplete();
                    onWriteData(readable, false);
                } catch (Exception e) {
                    if (!readableClosed) {
                        IOTools.close(readable);
                    }
                    try {
                        onError(bufferProvider, e);
                    } catch (IOException ignored) {
                    }
                    close();
                    return false;
                } finally {
                    writer.set(null);
                    if (isClosingOrClosed()) {
                        drainSending();
                    }
                }
            } else {
                safeCreateQueueIfNotExists();
                sending.add(readable);
                if (isClosingOrClosed()) {
                    drainSending();
                    return false;
                }
            }
            return write(bufferProvider);
        } else {
            sending.add(readable);
            if (isClosingOrClosed()) {
                drainSending();
                return false;
            }
            return write(bufferProvider);
        }
    }

    protected void safeCreateQueueIfNotExists() {
        if (sending == null)
            synchronized (this) {
                if (sending == null)
                    sending = createSendingQueue();
            }
    }

    protected Deque<ReadableData> createSendingQueue() {
        return new ConcurrentLinkedDeque<>();
    }

    /*
     * @return true if connection is ready to write data
     */
    public boolean write(ByteBufferProvider bufferProvider) {
        Queue<ReadableData> queue = this.sending;
        if (queue == null)
            return !isClosingOrClosed();
        if (isClosingOrClosed()) {
            drainSending();
            return false;
        }

        while (!queue.isEmpty() && !isClosingOrClosed() && writer.compareAndSet(null, bufferProvider)) {
            try {
                ReadableData readable;
                while (!isClosingOrClosed() && (readable = queue.peek()) != null) {
                    while (!readable.isComplete() && actualWrite(readable, bufferProvider)) {
                    }
                    if (isClosingOrClosed())
                        return false;
                    if (!readable.isComplete())
                        return false;

                    queue.poll();
                    readable.close();
                    readable.onComplete();
                    onWriteData(readable, !queue.isEmpty());
                }
            } catch (Exception e) {
                try {
                    onError(bufferProvider, e);
                } catch (IOException ignored) {
                }
                close();
                return false;
            } finally {
                writer.set(null);
                if (isClosingOrClosed()) {
                    drainSending();
                }
            }
        }
        return !isClosingOrClosed();
    }

    protected boolean tryAcquireFd() {
        int s;
        do {
            s = fdState.get();
            if (s < 0)
                return false;
        } while (!fdState.compareAndSet(s, s + 1));
        return true;
    }

    protected void releaseFd() {
        if (fdState.decrementAndGet() == CLOSING_BIT) {
            Thread waiter = closeWaiter;
            if (waiter != null) {
                LockSupport.unpark(waiter);
            }
        }
    }

    protected void markClosing() {
        int s;
        do {
            s = fdState.get();
            if (s < 0)
                return;
        } while (!fdState.compareAndSet(s, s | CLOSING_BIT));
    }

    protected void awaitFdIdle() {
        markClosing();
        if (fdState.get() == CLOSING_BIT)
            return;

        for (int i = 0; i < 64; i++) {
            if (fdState.get() == CLOSING_BIT)
                return;
            Thread.yield();
        }

        boolean interrupted = false;
        closeWaiter = Thread.currentThread();
        try {
            while (fdState.get() != CLOSING_BIT) {
                LockSupport.park(this);
                if (Thread.interrupted()) {
                    interrupted = true;
                }
            }
        } finally {
            closeWaiter = null;
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    protected int write(ByteBufferWrapper wrapper, int off, int len) throws IOException {
        if (!tryAcquireFd())
            return -1;
        try {
            if (!isAlive() || fd < 0)
                return -1;
            return epoll.write(this, wrapper.address, off, len);
        } finally {
            releaseFd();
        }
    }

    /*
     * @return true if connection is ready to write data
     */
    protected boolean actualWrite(ReadableData readable, ByteBufferProvider bufferProvider) throws IOException {
        if (isClosingOrClosed())
            return false;

        ByteBufferWrapper bb = readable.getByteBuffer(bufferProvider);
        bb.clear();
        int r = readable.read(bb);
        if (r > 0) {
            try {
//              int written = epoll.write(this, bb.address, bb.offset(), r);
                int written = write(bb, bb.offset(), r);
//                System.out.println("write: " + written + " (" + (readable.complete() - (r - written)) + "/" + readable.length() + ")" + " to " + this);
                if (written < 0) {
                    readable.unread(r);
                    return false;
                }
                if (written != r) {
                    readable.unread(r - written);
                    return false;
                }
                return true;
            } finally {
                bb.clear();
            }
        }
        return false;
    }

    public int read(byte[] b, int offset, int length, ByteBufferProvider bufferProvider) throws IOException {
        ByteBuffer bb = read(length, bufferProvider);
        int r = bb.limit();
        bb.get(b, offset, r);
        return r;
    }

    public ByteBuffer read(int length, ByteBufferProvider bufferProvider) throws IOException {
        ByteBufferWrapper bb = bufferProvider.getBuffer();
        bb.clear();
        int l = Math.min(length, bb.limit());
        int r = -1;
        if (tryAcquireFd()) {
            try {
                if (isAlive() && fd >= 0) {
                    r = epoll.read(this, bb.address, 0, l);
                }
            } finally {
                releaseFd();
            }
        }
        if (r > 0)
            bb.position(r);
        bb.flip();
        readyToRead = r == l;
        return bb.buffer();
    }

    public void close() {
        epoll.close(this);
    }

    protected void drainSending() {
        Queue<ReadableData> queue = this.sending;
        if (queue == null)
            return;

        while (!queue.isEmpty() && writer.compareAndSet(null, CLOSING_MARKER)) {
            try {
                ReadableData data;
                while ((data = queue.poll()) != null) {
                    IOTools.close(data);
                }
            } finally {
                writer.set(null);
            }
        }
    }

    public boolean isSecured() {
        return ssl != 0;
    }

    protected void enableOnWriteEvent() {
        if ((mode & EPOLLIN) != 0)
            epoll.mod(this, EPOLLIN | EPOLLOUT);
        else
            epoll.mod(this, EPOLLOUT);
    }

    protected void disableOnWriteEvent() {
        if ((mode & EPOLLIN) != 0)
            epoll.mod(this, EPOLLIN);
        else
            epoll.mod(this, 0);
    }

    protected void enableOnReadEvent() {
        if ((mode & EPOLLOUT) != 0)
            epoll.mod(this, EPOLLIN | EPOLLOUT);
        else
            epoll.mod(this, EPOLLIN);
    }

    protected void disableOnReadEvent() {
        if ((mode & EPOLLOUT) != 0)
            epoll.mod(this, EPOLLOUT);
        else
            epoll.mod(this, 0);
    }

    public void onWriteData(ReadableData readable, boolean hasMore) throws IOException {
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;

        Connection that = (Connection) o;

        if (initialFd != that.initialFd) return false;
        if (ip != that.ip) return false;
        if (port != that.port) return false;

        return true;
    }

    @Override
    public int hashCode() {
        int result = initialFd;
        result = 31 * result + ip;
        result = 31 * result + port;
        return result;
    }

    @Override
    public String toString() {
        return fd + " " + getIp() + ":" + port;
    }

    public int read(byte[] bytes, ByteBufferProvider bufferProvider) throws IOException {
        return read(bytes, 0, bytes.length, bufferProvider);
    }

    boolean isInvalid(long now) {
        return lastEvent <= now;
    }

    void setMode(int mode) {
        this.mode = mode;
    }

    int getMode() {
        return mode;
    }

    public void setIOThread(IOThread IOThread) {
        epoll = IOThread;
    }

    boolean prepareSSL() throws IOException {
        if (!sslPrepared) {
            synchronized (this) {
                if (ssl == 0)
                    ssl = epoll.createSSL(fd);

                if (!sslPrepared) {
                    try {
                        if (!clientMode)
                            sslPrepared = EpollSSL.acceptSSL(ssl);
                        else
                            sslPrepared = EpollSSL.connect(ssl);
                    } catch (IOException e) {
                        throw new IOException("SSL initialization failed", e);
                    }
                }
            }
        } else
            return true;

        return sslPrepared;
    }

    public void onRead(ByteBufferProvider bufferProvider) throws IOException {
        if (readListener != null)
            readListener.onRead(this, bufferProvider);
    }

    public void onWrite(ByteBufferProvider bufferProvider) throws IOException {
        if (!write(bufferProvider))
            return;

        if (writeListener != null)
            writeListener.onWrite(this, bufferProvider);
    }

    public void onConnect(ByteBufferProvider bufferProvider) throws IOException {
        if (connectListener != null)
            connectListener.onConnect(this, bufferProvider);
    }

    public void onDisconnect(ByteBufferProvider bufferProvider) throws IOException {
        if (disconnectListener != null)
            disconnectListener.onDisconnect(this, bufferProvider);
    }

    public void onError(ByteBufferProvider bufferProvider, Exception e) throws IOException {
        if (errorListener != null)
            errorListener.onError(this, e, bufferProvider);
    }

    public ReadListener<Connection> getReadListener() {
        return readListener;
    }

    public WriteListener<Connection> getWriteListener() {
        return writeListener;
    }

    protected EpollInputStream createInputStream(byte[] buffer, int currentOffset, int currentLimit, long contentLength) {
        return new EpollInputStream(this, buffer, currentOffset, currentLimit, contentLength);
    }

    protected EpollOutputStream createOutputStream() {
        return new EpollOutputStream(this);
    }

    public EpollInputStream getInputStream() {
        if (inputStream == null) {
            byte[] buffer = new byte[16 * 1024];
            inputStream = new EpollInputStream(this, buffer);
            readListener = (connection, bufferProvider) -> inputStream.wakeUp();
        }

        return inputStream;
    }

    public void flush() throws IOException {
        if (outputStream != null)
            outputStream.flush();
    }

    public EpollOutputStream getOutputStream() {
        if (outputStream == null) {
            outputStream = createOutputStream();
            writeListener = (connection, bufferProvider) -> outputStream.wakeUp();
        }

        return outputStream;
    }

    public void onRead(ReadListener<Connection> listener) {
        this.readListener = listener;
    }

    public void onWrite(WriteListener<Connection> listener) {
        this.writeListener = listener;
    }

    public void onConnect(ConnectListener<Connection> listener) {
        this.connectListener = listener;
    }

    public void onDisconnect(DisconnectListener<Connection> listener) {
        this.disconnectListener = listener;
    }

    public void onError(ErrorListener<Connection> listener) {
        this.errorListener = listener;
    }
}

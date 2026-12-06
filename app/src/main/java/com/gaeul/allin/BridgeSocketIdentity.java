package com.gaeul.allin;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Pairs each outbound bridge socket with the socket accepted by this in-process listener. */
final class BridgeSocketIdentity {
    private static final int ACCEPT_TIMEOUT_MS = 1200;
    private final ConcurrentHashMap<InetSocketAddress, CountDownLatch> pending = new ConcurrentHashMap<>();

    static Socket newSocket() {
        return new Socket(Proxy.NO_PROXY);
    }

    void connect(Socket socket, int port, int timeoutMs) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        InetSocketAddress target = new InetSocketAddress(LocalBridge.HOST, port);
        socket.bind(new InetSocketAddress(target.getAddress(), 0));
        InetSocketAddress source = (InetSocketAddress) socket.getLocalSocketAddress();
        CountDownLatch accepted = new CountDownLatch(1);
        if (pending.putIfAbsent(source, accepted) != null) throw new IOException("Bridge address already pending");
        try {
            socket.connect(target, Math.min(ACCEPT_TIMEOUT_MS, timeoutMs));
            long wait = Math.min(deadline - System.nanoTime(), TimeUnit.MILLISECONDS.toNanos(ACCEPT_TIMEOUT_MS));
            if (wait <= 0 || !accepted.await(wait, TimeUnit.NANOSECONDS)) {
                throw new SocketTimeoutException("Gateway did not accept the bridge connection");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Bridge connection interrupted");
        } finally {
            pending.remove(source, accepted);
        }
    }

    void accepted(Socket socket) {
        if (!LocalBridge.HOST.equals(socket.getLocalAddress().getHostAddress())) return;
        CountDownLatch match = pending.get(socket.getRemoteSocketAddress());
        if (match != null) match.countDown();
    }
}

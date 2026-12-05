package com.seelantech.testcontainers.awsemulator;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Forwards TCP connections from a loopback port to a remote address, without looking at the bytes.
 * <p>
 * The emulator's certificate only names {@code localhost}, {@code 127.0.0.1} and {@code ::1}. When Docker runs on
 * another host, clients connect through this forwarder so that the name they verify still matches, and TLS stays
 * end to end between the client and the emulator.
 */
final class LoopbackForwarder implements Closeable {

    private final ServerSocket server;

    private final String targetHost;

    private final int targetPort;

    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();

    private final Thread acceptor;

    LoopbackForwarder(String targetHost, int targetPort) throws IOException {
        this.targetHost = targetHost;
        this.targetPort = targetPort;
        this.server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        this.acceptor = daemon(this::accept);
    }

    int getPort() {
        return server.getLocalPort();
    }

    private void accept() {
        while (!server.isClosed()) {
            try {
                Socket client = server.accept();
                daemon(() -> connect(client));
            } catch (IOException e) {
                // closed, or a single failed accept: the loop condition decides
            }
        }
    }

    private void connect(Socket client) {
        sockets.add(client);
        try (Socket in = client; Socket out = new Socket(targetHost, targetPort)) {
            sockets.add(out);
            Thread upstream = daemon(() -> pump(in, out));
            pump(out, in);
            upstream.join();
            sockets.remove(out);
        } catch (IOException e) {
            // the client sees its connection closed
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            sockets.remove(client);
        }
    }

    private static void pump(Socket from, Socket to) {
        byte[] buffer = new byte[16 * 1024];
        try {
            InputStream input = from.getInputStream();
            OutputStream output = to.getOutputStream();
            for (int read = input.read(buffer); read != -1; read = input.read(buffer)) {
                output.write(buffer, 0, read);
                output.flush();
            }
            to.shutdownOutput();
        } catch (IOException e) {
            closeQuietly(from);
            closeQuietly(to);
        }
    }

    private static Thread daemon(Runnable task) {
        Thread thread = new Thread(task, "aws-emulator-forwarder");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException e) {
            // nothing left to do
        }
    }

    @Override
    public void close() {
        closeQuietly(server);
        // On Linux the port stays open until the thread blocked in accept() has left it.
        try {
            acceptor.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        sockets.forEach(LoopbackForwarder::closeQuietly);
    }
}

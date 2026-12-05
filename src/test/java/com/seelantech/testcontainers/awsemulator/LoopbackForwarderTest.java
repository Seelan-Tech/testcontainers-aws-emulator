package com.seelantech.testcontainers.awsemulator;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LoopbackForwarderTest {

    @Test
    void forwardsBothWaysAndStopsOnClose() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread echo = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
                    new PrintWriter(socket.getOutputStream(), true).println("echo " + in.readLine());
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
            echo.start();

            LoopbackForwarder forwarder = new LoopbackForwarder("127.0.0.1", server.getLocalPort());
            int port = forwarder.getPort();
            try (Socket client = new Socket("127.0.0.1", port)) {
                client.setSoTimeout(5_000);
                new PrintWriter(client.getOutputStream(), true).println("hello");
                BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream()));
                assertThat(in.readLine()).isEqualTo("echo hello");
                assertThat(in.readLine()).isNull();
            } finally {
                forwarder.close();
            }
            echo.join(5_000);

            assertThatThrownBy(() -> new Socket("127.0.0.1", port).close()).isInstanceOf(IOException.class);
        }
    }
}

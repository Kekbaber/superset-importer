package com.company.supersetimporter.service;

import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SupersetClientTimeoutTest {

    @Test
    void requestTimesOutWhenServerHangs() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            Thread t = new Thread(() -> {
                try (Socket ignored = server.accept()) {
                    Thread.sleep(15_000);
                } catch (Exception ignored) {
                    // test helper
                }
            });
            t.setDaemon(true);
            t.start();

            SupersetClient client = new SupersetClient(Duration.ofSeconds(2), Duration.ofSeconds(1));
            long start = System.currentTimeMillis();
            RuntimeException ex = assertThrows(RuntimeException.class,
                    () -> client.login("http://127.0.0.1:" + port, "u", "p"));
            long elapsed = System.currentTimeMillis() - start;

            assertTrue(ex.getMessage() != null && ex.getMessage().contains("timed out"),
                    String.valueOf(ex.getMessage()));
            assertTrue(elapsed < 8000, "request took too long: " + elapsed + " ms");
        }
    }
}

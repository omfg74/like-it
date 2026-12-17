package ru.likeit.link;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SocketExchangeTest {

    @TempDir
    Path dir;

    @Test
    void connectsToTheGivenAddressAndSendsTheOriginalHost() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread accepted = new Thread(() -> serve(server, false));
            accepted.start();
            SafeHttp.Response response = new SocketExchange().send(request(server.getLocalPort(), false, "shop.test"));
            accepted.join(3000);
            assertEquals("ok", new String(response.body(), StandardCharsets.US_ASCII));
        }
    }

    @Test
    void tlsChecksTheOriginalNameWhileConnectingToThePinnedAddress() throws Exception {
        Path store = dir.resolve("store.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process process = new ProcessBuilder(keytool, "-genkeypair", "-alias", "shop", "-keyalg", "RSA",
                "-keysize", "2048", "-dname", "CN=shop.test", "-keystore", store.toString(),
                "-storetype", "PKCS12", "-storepass", "changeit", "-validity", "1")
                .redirectErrorStream(true)
                .start();
        assertEquals(0, process.waitFor(), new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            keys.load(in, "changeit".toCharArray());
        }
        SSLContext serverContext = SSLContext.getInstance("TLS");
        KeyManagerFactory keysFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keysFactory.init(keys, "changeit".toCharArray());
        serverContext.init(keysFactory.getKeyManagers(), null, null);
        SSLContext clientContext = SSLContext.getInstance("TLS");
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(keys);
        clientContext.init(null, trust.getTrustManagers(), null);

        try (SSLServerSocket server = (SSLServerSocket) serverContext.getServerSocketFactory()
                .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread accepted = new Thread(() -> serve(server, true));
            accepted.start();
            SocketExchange exchange = new SocketExchange(clientContext);
            SafeHttp.Response response = exchange.send(request(server.getLocalPort(), true, "shop.test"));
            assertEquals("ok", new String(response.body(), StandardCharsets.US_ASCII));
            assertThrows(Exception.class, () -> exchange.send(request(server.getLocalPort(), true, "other.test")));
            accepted.join(3000);
        }
    }

    private static SafeHttp.RemoteRequest request(int port, boolean https, String host) throws Exception {
        return new SafeHttp.RemoteRequest(InetAddress.getByName("127.0.0.1"), host, port, https, "/a", 1000,
                Duration.ofSeconds(2), Duration.ofSeconds(2));
    }

    private static void serve(ServerSocket server, boolean onceMore) {
        try {
            answer(server);
            if (onceMore) answer(server);
        } catch (Exception e) {
            // клиент уже получил ошибку рукопожатия и закрыл сокет
        }
    }

    private static void answer(ServerSocket server) throws Exception {
        try (Socket socket = server.accept()) {
            String head = readHead(socket);
            if (!head.startsWith("GET /a HTTP/1.1\r\n") || !head.contains("Host: shop.test")) {
                throw new IllegalStateException(head);
            }
            String lower = head.toLowerCase();
            if (lower.contains("cookie") || lower.contains("authorization")) {
                throw new IllegalStateException(head);
            }
            byte[] body = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                    .getBytes(StandardCharsets.US_ASCII);
            socket.getOutputStream().write(body);
        }
    }

    private static String readHead(Socket socket) throws Exception {
        StringBuilder head = new StringBuilder();
        int matched = 0;
        while (matched < 4 && head.length() < 8000) {
            int b = socket.getInputStream().read();
            if (b < 0) break;
            head.append((char) b);
            char expected = matched == 0 || matched == 2 ? '\r' : '\n';
            matched = b == expected ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        return head.toString();
    }
}

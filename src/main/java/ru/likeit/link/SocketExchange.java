package ru.likeit.link;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.util.List;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

import org.springframework.stereotype.Component;

/** Сокет на переданный IP. Для HTTPS имя из запроса уходит в SNI и в проверку сертификата. */
@Component
public class SocketExchange implements SafeHttp.Exchange {

    private final SSLContext sslContext;

    public SocketExchange() {
        this(defaultContext());
    }

    SocketExchange(SSLContext sslContext) {
        this.sslContext = sslContext;
    }

    @Override
    public SafeHttp.Response send(SafeHttp.RemoteRequest request) throws IOException {
        Socket socket = new Socket();
        Socket active = socket;
        try {
            socket.connect(new InetSocketAddress(request.address(), request.port()),
                    (int) request.connectTimeout().toMillis());
            socket.setSoTimeout((int) request.readTimeout().toMillis());
            if (request.https()) active = tls(socket, request.hostname(), request.port());
            active.getOutputStream().write(requestHead(request));
            active.getOutputStream().flush();
            return HttpResponseReader.read(active.getInputStream(), request.maxBytes());
        } finally {
            active.close();
        }
    }

    static byte[] requestHead(SafeHttp.RemoteRequest request) {
        String host = request.hostname();
        boolean defaultPort = request.https() ? request.port() == 443 : request.port() == 80;
        String hostHeader = host;
        if (host.indexOf(':') >= 0 && !host.startsWith("[")) hostHeader = "[" + host + "]";
        if (!defaultPort) hostHeader = hostHeader + ":" + request.port();
        String head = "GET " + request.pathAndQuery() + " HTTP/1.1\r\n"
                + "Host: " + hostHeader + "\r\n"
                + "User-Agent: like-it/1.12 (link preview)\r\n"
                + "Accept: text/html,application/xhtml+xml,image/avif,image/webp,image/*,*/*;q=0.1\r\n"
                + "Accept-Language: ru\r\n"
                + "Accept-Encoding: gzip\r\n"
                + "Connection: close\r\n"
                + "\r\n";
        return head.getBytes(StandardCharsets.US_ASCII);
    }

    private Socket tls(Socket socket, String hostname, int port) throws IOException {
        SSLSocket ssl = (SSLSocket) sslContext.getSocketFactory().createSocket(socket, hostname, port, true);
        SSLParameters params = ssl.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");
        if (PublicAddresses.literal(hostname).isEmpty()) {
            params.setServerNames(List.of(new SNIHostName(hostname)));
        }
        ssl.setSSLParameters(params);
        ssl.startHandshake();
        return ssl;
    }

    private static SSLContext defaultContext() {
        try {
            return SSLContext.getDefault();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Нет TLS", e);
        }
    }
}

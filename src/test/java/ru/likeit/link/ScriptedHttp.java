package ru.likeit.link;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Подставные DNS и HTTP. В сеть не ходит. */
public final class ScriptedHttp implements SafeHttp.Lookup, SafeHttp.Exchange {

    final Map<String, List<InetAddress>> dns = new LinkedHashMap<>();
    final Map<String, SafeHttp.Response> pages = new LinkedHashMap<>();
    public final List<SafeHttp.RemoteRequest> calls = new ArrayList<>();
    public IOException failure;

    public void reset() {
        dns.clear();
        pages.clear();
        calls.clear();
        failure = null;
    }

    static InetAddress ip(String literal) {
        try {
            return InetAddress.getByName(literal);
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    public void host(String name, String address) {
        dns.put(name, List.of(ip(address)));
    }

    public void page(String host, int port, String path, SafeHttp.Response response) {
        pages.put(host + ":" + port + path, response);
    }

    public static SafeHttp.Response ok(String type, byte[] body) {
        return new SafeHttp.Response(200, null, type, body, false);
    }

    static SafeHttp.Response redirect(String location) {
        return new SafeHttp.Response(302, location, "text/plain", new byte[0], false);
    }

    @Override
    public List<InetAddress> resolve(String hostname) throws IOException {
        List<InetAddress> found = dns.get(hostname);
        if (found == null) throw new UnknownHostException(hostname);
        return found;
    }

    @Override
    public SafeHttp.Response send(SafeHttp.RemoteRequest request) throws IOException {
        calls.add(request);
        if (failure != null) throw failure;
        SafeHttp.Response response = pages.get(request.hostname() + ":" + request.port() + request.pathAndQuery());
        if (response == null) throw new IOException("нет заглушки " + request.hostname() + request.pathAndQuery());
        return response;
    }
}

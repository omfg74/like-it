package ru.likeit.link;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

import org.springframework.stereotype.Component;

/** Системный DNS. Вызывается один раз на переход, дальше сокет идёт на выбранный адрес. */
@Component
public class SystemLookup implements SafeHttp.Lookup {

    @Override
    public List<InetAddress> resolve(String hostname) throws UnknownHostException {
        return List.of(InetAddress.getAllByName(hostname));
    }
}

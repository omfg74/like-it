package ru.likeit.link;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Optional;

/** Публичный ли адрес. Локальные, серые и служебные диапазоны к импорту не допускаются. */
public final class PublicAddresses {

    private PublicAddresses() {
    }

    public static boolean isBlockedName(String host) {
        if (host == null || host.isBlank()) return true;
        String name = host.toLowerCase(Locale.ROOT);
        if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        return name.equals("localhost")
                || name.endsWith(".localhost")
                || name.equals("metadata.google.internal");
    }

    public static boolean isPublic(InetAddress address) {
        if (address == null) return false;
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return false;
        }
        if (address instanceof Inet6Address v6 && mappedV4(v6) != null) {
            return isPublic(mappedV4(v6));
        }
        byte[] raw = address.getAddress();
        if (raw.length == 4) return publicV4(raw);
        if (raw.length == 16) return publicV6(raw);
        return false;
    }

    /** IP в тексте адреса, включая короткие и десятичные формы. Пусто — это имя, его отдаём DNS. */
    public static Optional<InetAddress> literal(String host) {
        if (host == null || host.isBlank()) return Optional.empty();
        String h = host;
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if (h.indexOf(':') >= 0) return ipv6Literal(h);
        if (h.matches("(?i)0x[0-9a-f]+")) {
            try {
                return Optional.ofNullable(fromLong(Long.parseUnsignedLong(h.substring(2), 16)));
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
        }
        if (h.matches("\\d+(\\.\\d+){0,3}")) return Optional.ofNullable(fromDotted(h));
        return Optional.empty();
    }

    private static Optional<InetAddress> ipv6Literal(String host) {
        try {
            InetAddress address = InetAddress.getByName(host);
            if (address instanceof Inet6Address) return Optional.of(address);
        } catch (UnknownHostException e) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    private static InetAddress mappedV4(Inet6Address address) {
        byte[] raw = address.getAddress();
        for (int i = 0; i < 10; i++) {
            if (raw[i] != 0) return null;
        }
        if (raw[10] != (byte) 0xff || raw[11] != (byte) 0xff) return null;
        byte[] v4 = new byte[] {raw[12], raw[13], raw[14], raw[15]};
        try {
            return InetAddress.getByAddress(v4);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private static boolean publicV4(byte[] raw) {
        int a = raw[0] & 0xff;
        int b = raw[1] & 0xff;
        int c = raw[2] & 0xff;
        if (a == 0 || a >= 224) return false;
        if (a == 100 && b >= 64 && b <= 127) return false;
        if (a == 192 && b == 0 && (c == 0 || c == 2)) return false;
        if (a == 198 && (b == 18 || b == 19)) return false;
        if (a == 198 && b == 51 && c == 100) return false;
        if (a == 203 && b == 0 && c == 113) return false;
        return true;
    }

    private static boolean publicV6(byte[] raw) {
        if ((raw[0] & 0xfe) == 0xfc) return false;
        if (raw[0] == 0x20 && raw[1] == 0x01 && raw[2] == 0x0d && raw[3] == (byte) 0xb8) return false;
        if (raw[0] == 0x01 && raw[1] == 0x00) return false;
        return true;
    }

    private static InetAddress fromDotted(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length < 1 || parts.length > 4) return null;
        long[] values = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].isEmpty() || parts[i].length() > 10) return null;
            try {
                values[i] = Long.parseLong(parts[i]);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        long ip;
        if (parts.length == 1) {
            ip = values[0];
        } else if (parts.length == 2) {
            if (values[0] > 255 || values[1] > 0xffffffL) return null;
            ip = (values[0] << 24) | values[1];
        } else if (parts.length == 3) {
            if (values[0] > 255 || values[1] > 255 || values[2] > 0xffffL) return null;
            ip = (values[0] << 24) | (values[1] << 16) | values[2];
        } else {
            if (values[0] > 255 || values[1] > 255 || values[2] > 255 || values[3] > 255) return null;
            ip = (values[0] << 24) | (values[1] << 16) | (values[2] << 8) | values[3];
        }
        return fromLong(ip);
    }

    private static InetAddress fromLong(long ip) {
        if (ip < 0 || ip > 0xffffffffL) return null;
        byte[] raw = new byte[] {
                (byte) (ip >> 24),
                (byte) (ip >> 16),
                (byte) (ip >> 8),
                (byte) ip
        };
        try {
            InetAddress address = InetAddress.getByAddress(raw);
            if (!(address instanceof Inet4Address)) return null;
            return address;
        } catch (UnknownHostException e) {
            return null;
        }
    }
}

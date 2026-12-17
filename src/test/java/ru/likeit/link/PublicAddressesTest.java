package ru.likeit.link;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;

import org.junit.jupiter.api.Test;

class PublicAddressesTest {

    @Test
    void blocksNonPublicRangesAndNumericTricks() throws Exception {
        assertFalse(PublicAddresses.isPublic(InetAddress.getByName("127.0.0.1")));
        assertFalse(PublicAddresses.isPublic(InetAddress.getByName("10.1.2.3")));
        assertFalse(PublicAddresses.isPublic(InetAddress.getByName("172.16.5.5")));
        assertFalse(PublicAddresses.isPublic(InetAddress.getByName("192.168.1.1")));
        assertFalse(PublicAddresses.isPublic(InetAddress.getByName("169.254.169.254")));
        assertFalse(PublicAddresses.isPublic(InetAddress.getByName("100.64.0.1")));
        assertFalse(PublicAddresses.isPublic(InetAddress.getByName("0.0.0.0")));
        assertFalse(PublicAddresses.isPublic(InetAddress.getByName("255.255.255.255")));
        assertFalse(PublicAddresses.isPublic(InetAddress.getByName("::1")));
        assertFalse(PublicAddresses.isPublic(InetAddress.getByName("fd00::1")));
        assertFalse(PublicAddresses.isPublic(InetAddress.getByName("fe80::1")));
        assertFalse(PublicAddresses.isPublic(InetAddress.getByName("::ffff:10.0.0.1")));
        assertFalse(PublicAddresses.isPublic(PublicAddresses.literal("127.1").orElseThrow()));
        assertFalse(PublicAddresses.isPublic(PublicAddresses.literal("2130706433").orElseThrow()));
        assertFalse(PublicAddresses.isPublic(PublicAddresses.literal("0x7f000001").orElseThrow()));
        assertTrue(PublicAddresses.isBlockedName("localhost"));
        assertTrue(PublicAddresses.isBlockedName("metadata.google.internal"));
    }

    @Test
    void allowsOrdinaryPublicAddresses() throws Exception {
        assertTrue(PublicAddresses.isPublic(InetAddress.getByName("8.8.8.8")));
        assertTrue(PublicAddresses.isPublic(InetAddress.getByName("1.1.1.1")));
        assertTrue(PublicAddresses.isPublic(InetAddress.getByName("2001:4860:4860::8888")));
        assertTrue(PublicAddresses.isPublic(InetAddress.getByName("::ffff:8.8.8.8")));
        assertFalse(PublicAddresses.isBlockedName("shop.test"));
        assertTrue(PublicAddresses.literal("shop.test").isEmpty());
    }
}

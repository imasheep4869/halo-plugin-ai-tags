package com.akvicor.aitags.security;

import java.net.InetAddress;
import java.net.URI;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AddressGuardTest {

    @Test
    void rejectsCloudMetadataAndReservedIpv4() throws Exception {
        String[] blocked = {
            "169.254.169.254", // AWS / GCP / Azure metadata
            "100.100.100.200", // Alibaba Cloud metadata
            "169.254.170.2",   // AWS ECS task metadata
            "100.64.0.1",      // RFC 6598 CGNAT
            "127.0.0.1",       // Loopback
            "10.0.0.1",        // RFC 1918
            "172.16.0.1",      // RFC 1918
            "192.168.1.1",     // RFC 1918
            "0.0.0.0",         // Unspecified
            "198.18.0.1",      // Benchmarking
            "192.0.2.1",       // TEST-NET-1
            "203.0.113.1",     // TEST-NET-3
            "224.0.0.1",       // Multicast
            "240.0.0.1"        // Reserved
        };
        for (String ip : blocked) {
            InetAddress addr = InetAddress.getByName(ip);
            assertThrows(IllegalArgumentException.class,
                () -> AddressGuard.rejectIfUnsafe(addr, ip),
                "Expected rejection for " + ip);
        }
    }

    @Test
    void rejectsUnsafeIpv6AndIpv4Mapped() throws Exception {
        String[] blocked = {
            "::1",
            "::",
            "fe80::1",
            "fd00:ec2::254",
            "fc00::1",
            "ff02::1",
            "64:ff9b::1.2.3.4",
            "2001:db8::1"
        };
        for (String ip : blocked) {
            InetAddress addr = InetAddress.getByName(ip);
            assertThrows(IllegalArgumentException.class,
                () -> AddressGuard.rejectIfUnsafe(addr, ip),
                "Expected rejection for " + ip);
        }

        // IPv4-mapped IPv6 bytes (::ffff:100.100.100.200 and ::ffff:127.0.0.1)
        byte[] mappedAliyun = new byte[] {
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff,
            100, 100, 100, (byte) 200
        };
        InetAddress aliyunV6 = InetAddress.getByAddress("aliyun-v6", mappedAliyun);
        assertThrows(IllegalArgumentException.class,
            () -> AddressGuard.rejectIfUnsafe(aliyunV6, "aliyun-v6"));
    }

    @Test
    void rejectsNonHttpSchemes() {
        assertThrows(IllegalArgumentException.class, () -> AddressGuard.assertSafe("file:///etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> AddressGuard.assertSafe("ftp://example.com/a.md"));
        assertThrows(IllegalArgumentException.class, () -> AddressGuard.assertSafe(URI.create("gopher://127.0.0.1:80")));
    }

    @Test
    void allowsPublicAddresses() throws Exception {
        InetAddress publicV4 = InetAddress.getByName("93.184.216.34");
        assertDoesNotThrow(() -> AddressGuard.rejectIfUnsafe(publicV4, "example.com"));

        InetAddress publicV6 = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946");
        assertDoesNotThrow(() -> AddressGuard.rejectIfUnsafe(publicV6, "example.com"));
    }
}

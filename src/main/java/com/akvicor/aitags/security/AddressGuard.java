package com.akvicor.aitags.security;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.springframework.util.StringUtils;

/**
 * 出站地址安全校验：防止服务端请求被诱导访问回环、内网、链路本地、
 * 组播、保留段或云元数据等特殊用途地址（SSRF 防护）。
 *
 * <p>校验在每次发起请求、以及每次跟随重定向后分别执行；只允许 http / https 协议，
 * 并返回已校验的解析地址清单供连接层固定使用，消除 DNS 重绑定窗口。
 * DNS 解析为阻塞调用，调用方需在 boundedElastic 调度上执行本类方法。</p>
 */
public final class AddressGuard {

    /** 显式列出的云厂商元数据地址（含 AWS/GCP/Azure、阿里云、AWS ECS 等）。 */
    private static final Set<String> CLOUD_METADATA = Set.of(
        "169.254.169.254",
        "100.100.100.200",
        "169.254.170.2",
        "fd00:ec2::254"
    );

    /** 已校验的解析目标（URI 与已校验的 IP 列表）。 */
    public record ResolvedTarget(URI uri, List<InetAddress> addresses) {
    }

    private AddressGuard() {
    }

    /** 校验原始地址合法且目标地址安全，返回归一化后的 URI。 */
    public static URI assertSafe(String rawUrl) throws URISyntaxException, UnknownHostException {
        return assertSafeAndResolve(rawUrl).uri();
    }

    /** 校验 URI 协议与主机地址。 */
    public static void assertSafe(URI uri) throws UnknownHostException {
        assertSafeAndResolve(uri);
    }

    /** 校验原始地址合法且目标地址安全，返回归一化 URI 与已校验的解析 IP 列表。 */
    public static ResolvedTarget assertSafeAndResolve(String rawUrl) throws URISyntaxException, UnknownHostException {
        if (!StringUtils.hasText(rawUrl)) {
            throw new IllegalArgumentException("地址为空");
        }
        URI uri = new URI(rawUrl.trim());
        return assertSafeAndResolve(uri);
    }

    /** 校验 URI 协议与主机地址，返回已校验的解析 IP 列表。 */
    public static ResolvedTarget assertSafeAndResolve(URI uri) throws UnknownHostException {
        if (uri == null || !StringUtils.hasText(uri.getScheme())) {
            throw new IllegalArgumentException("地址缺少协议");
        }
        String scheme = uri.getScheme().toLowerCase();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("仅支持 http / https 协议：" + scheme);
        }
        String host = uri.getHost();
        if (!StringUtils.hasText(host)) {
            throw new IllegalArgumentException("地址缺少主机名");
        }
        InetAddress[] addresses = InetAddress.getAllByName(host);
        if (addresses.length == 0) {
            throw new UnknownHostException("域名未解析到任何地址：" + host);
        }
        for (InetAddress address : addresses) {
            rejectIfUnsafe(address, host);
        }
        return new ResolvedTarget(uri, List.of(addresses));
    }

    /** 基于基地址解析重定向 Location，并对新地址做安全校验。 */
    public static URI resolveRedirect(URI base, String location) throws URISyntaxException, UnknownHostException {
        return resolveRedirectTarget(base, location).uri();
    }

    /** 基于基地址解析重定向 Location，并对新地址做安全校验，返回固定 IP 目标。 */
    public static ResolvedTarget resolveRedirectTarget(URI base, String location)
        throws URISyntaxException, UnknownHostException {
        if (!StringUtils.hasText(location)) {
            throw new IllegalArgumentException("重定向缺少 Location");
        }
        URI next = base.resolve(location.trim());
        return assertSafeAndResolve(next);
    }

    static void rejectIfUnsafe(InetAddress address, String host) {
        String hostLabel = StringUtils.hasText(host) ? host : address.getHostAddress();
        if (CLOUD_METADATA.contains(address.getHostAddress())) {
            throw new IllegalArgumentException("禁止访问云元数据地址：" + hostLabel);
        }
        if (address.isLoopbackAddress()) {
            throw new IllegalArgumentException("禁止访问回环地址：" + hostLabel);
        }
        if (address.isAnyLocalAddress()) {
            throw new IllegalArgumentException("禁止访问未指定本地地址：" + hostLabel);
        }
        if (address.isLinkLocalAddress()) {
            throw new IllegalArgumentException("禁止访问链路本地地址：" + hostLabel);
        }
        if (address.isMulticastAddress()) {
            throw new IllegalArgumentException("禁止访问组播地址：" + hostLabel);
        }
        if (address.isSiteLocalAddress()) {
            throw new IllegalArgumentException("禁止访问内网私有地址：" + hostLabel);
        }
        if (address instanceof Inet4Address inet4) {
            rejectUnsafeIpv4(inet4.getAddress(), hostLabel);
        } else if (address instanceof Inet6Address inet6) {
            rejectUnsafeIpv6(inet6, hostLabel);
        }
    }

    private static void rejectUnsafeIpv4(byte[] addr, String hostLabel) {
        if (addr.length != 4) {
            throw new IllegalArgumentException("非法 IPv4 地址：" + hostLabel);
        }
        int b0 = addr[0] & 0xFF;
        int b1 = addr[1] & 0xFF;
        int b2 = addr[2] & 0xFF;

        // 0.0.0.0/8 ("this network")
        if (b0 == 0) {
            throw new IllegalArgumentException("禁止访问未指定保留地址：" + hostLabel);
        }
        // 10.0.0.0/8
        if (b0 == 10) {
            throw new IllegalArgumentException("禁止访问内网私有地址：" + hostLabel);
        }
        // 100.64.0.0/10 (RFC 6598 CGNAT，含阿里云元数据 100.100.100.200)
        if (b0 == 100 && (b1 & 0xC0) == 64) {
            throw new IllegalArgumentException("禁止访问共享/云内网地址段：" + hostLabel);
        }
        // 127.0.0.0/8
        if (b0 == 127) {
            throw new IllegalArgumentException("禁止访问回环地址：" + hostLabel);
        }
        // 169.254.0.0/16
        if (b0 == 169 && b1 == 254) {
            throw new IllegalArgumentException("禁止访问链路本地地址：" + hostLabel);
        }
        // 172.16.0.0/12
        if (b0 == 172 && b1 >= 16 && b1 <= 31) {
            throw new IllegalArgumentException("禁止访问内网私有地址：" + hostLabel);
        }
        // 192.0.0.0/24, 192.0.2.0/24, 192.88.99.0/24, 192.168.0.0/16
        if (b0 == 192 && ((b1 == 0 && (b2 == 0 || b2 == 2)) || (b1 == 88 && b2 == 99) || b1 == 168)) {
            throw new IllegalArgumentException("禁止访问保留或内网地址：" + hostLabel);
        }
        // 198.18.0.0/15 (基准测试), 198.51.100.0/24 (TEST-NET-2)
        if (b0 == 198 && (b1 == 18 || b1 == 19 || (b1 == 51 && b2 == 100))) {
            throw new IllegalArgumentException("禁止访问保留地址段：" + hostLabel);
        }
        // 203.0.113.0/24 (TEST-NET-3)
        if (b0 == 203 && b1 == 0 && b2 == 113) {
            throw new IllegalArgumentException("禁止访问保留地址段：" + hostLabel);
        }
        // 224.0.0.0/4 (组播), 240.0.0.0/4 (保留/广播)
        if ((b0 & 0xF0) >= 224) {
            throw new IllegalArgumentException("禁止访问组播或保留地址：" + hostLabel);
        }
    }

    private static void rejectUnsafeIpv6(Inet6Address address, String hostLabel) {
        byte[] addr = address.getAddress();
        if (addr.length != 16) {
            throw new IllegalArgumentException("非法 IPv6 地址：" + hostLabel);
        }
        // fc00::/7 (Unique Local Address)
        if ((addr[0] & 0xFE) == 0xFC) {
            throw new IllegalArgumentException("禁止访问 IPv6 本地单播地址：" + hostLabel);
        }
        // ::ffff:0:0/96 (IPv4-mapped IPv6)
        boolean ipv4Mapped = true;
        for (int i = 0; i < 10; i++) {
            if (addr[i] != 0) {
                ipv4Mapped = false;
                break;
            }
        }
        if (ipv4Mapped && (addr[10] & 0xFF) == 0xFF && (addr[11] & 0xFF) == 0xFF) {
            byte[] v4 = new byte[] { addr[12], addr[13], addr[14], addr[15] };
            rejectUnsafeIpv4(v4, hostLabel);
            return;
        }
        int b0 = addr[0] & 0xFF;
        int b1 = addr[1] & 0xFF;
        int b2 = addr[2] & 0xFF;
        int b3 = addr[3] & 0xFF;
        // 64:ff9b::/96 & 64:ff9b:1::/48 (NAT64)
        if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B) {
            throw new IllegalArgumentException("禁止访问 NAT64 保留地址：" + hostLabel);
        }
        // 100::/64 (Discard-Only)
        if (b0 == 0x01 && b1 == 0x00 && b2 == 0x00 && b3 == 0x00) {
            throw new IllegalArgumentException("禁止访问保留地址段：" + hostLabel);
        }
        // 2001:db8::/32 (Documentation), 2001::/32 (Teredo)
        if (b0 == 0x20 && b1 == 0x01 && ((b2 == 0x0D && b3 == 0xB8) || (b2 == 0x00 && b3 == 0x00))) {
            throw new IllegalArgumentException("禁止访问保留或隧道地址段：" + hostLabel);
        }
        // 2002::/16 (6to4)
        if (b0 == 0x20 && b1 == 0x02) {
            throw new IllegalArgumentException("禁止访问 6to4 隧道地址段：" + hostLabel);
        }
    }

    /** 仅供审计/诊断使用：返回解析到的地址清单。 */
    public static List<InetAddress> resolve(String host) throws UnknownHostException {
        return Arrays.asList(InetAddress.getAllByName(host));
    }
}

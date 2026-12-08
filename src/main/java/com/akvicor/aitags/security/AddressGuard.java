package com.akvicor.aitags.security;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;

import org.springframework.util.StringUtils;

/**
 * 出站地址安全校验：防止服务端请求被诱导访问回环、内网、链路本地、
 * 组播或云元数据等特殊用途地址（SSRF 防护）。
 *
 * <p>校验在每次发起请求、以及每次跟随重定向后分别执行；只允许 http / https 协议。
 * DNS 解析为阻塞调用，调用方需在 boundedElastic 调度上执行本类方法。</p>
 */
public final class AddressGuard {

    /** 云厂商元数据地址（链路本地段内，这里显式列出便于审计）。 */
    private static final List<String> CLOUD_METADATA = List.of("169.254.169.254", "fd00:ec2::254");

    private AddressGuard() {
    }

    /** 校验原始地址合法且目标地址安全，返回归一化后的 URI。 */
    public static URI assertSafe(String rawUrl) throws URISyntaxException, UnknownHostException {
        if (!StringUtils.hasText(rawUrl)) {
            throw new IllegalArgumentException("地址为空");
        }
        URI uri = new URI(rawUrl.trim());
        assertSafe(uri);
        return uri;
    }

    /** 校验 URI 协议与主机地址。 */
    public static void assertSafe(URI uri) throws UnknownHostException {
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
        for (InetAddress address : addresses) {
            rejectIfUnsafe(address, host);
        }
    }

    /** 基于基地址解析重定向 Location，并对新地址做安全校验。 */
    public static URI resolveRedirect(URI base, String location) throws URISyntaxException, UnknownHostException {
        if (!StringUtils.hasText(location)) {
            throw new IllegalArgumentException("重定向缺少 Location");
        }
        URI next = base.resolve(location.trim());
        assertSafe(next);
        return next;
    }

    private static void rejectIfUnsafe(InetAddress address, String host) {
        String hostLabel = StringUtils.hasText(host) ? host : address.getHostAddress();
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
        if (address instanceof Inet6Address inet6 && isUniqueLocal(inet6)) {
            throw new IllegalArgumentException("禁止访问 IPv6 本地单播地址：" + hostLabel);
        }
        if (CLOUD_METADATA.contains(address.getHostAddress())) {
            throw new IllegalArgumentException("禁止访问云元数据地址：" + hostLabel);
        }
    }

    /** RFC 4193 unique local address：fc00::/7（首字节高 4 位为 1111，即 fc 或 fd）。 */
    private static boolean isUniqueLocal(Inet6Address address) {
        byte[] addr = address.getAddress();
        return addr.length == 16 && (addr[0] & 0xFE) == 0xFC;
    }

    /** 仅供审计/诊断使用：返回解析到的地址清单。 */
    public static List<InetAddress> resolve(String host) throws UnknownHostException {
        return Arrays.asList(InetAddress.getAllByName(host));
    }
}

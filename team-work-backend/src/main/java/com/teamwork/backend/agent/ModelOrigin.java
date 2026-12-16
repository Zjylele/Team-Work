package com.teamwork.backend.agent;

import com.teamwork.backend.common.ApiException;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Set;

record ModelOrigin(URI uri, String origin, String path) {
    static ModelOrigin parse(String value) {
        try {
            URI uri = URI.create(value.strip());
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            String path = uri.getRawPath();
            if ((!scheme.equals("http") && !scheme.equals("https"))
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || port == 0 || port > 65535
                    || host.contains("%") || host.endsWith(".")
                    || !path.matches("(?:/[A-Za-z0-9._~-]+)*/?")
                    || !uri.normalize().getRawPath().equals(path)
                    || Set.of("metadata", "metadata.google.internal",
                            "instance-data", "instance-data.ec2.internal").contains(host)) {
                throw invalid();
            }
            int defaultPort = scheme.equals("https") ? 443 : 80;
            String origin = scheme + "://" + host;
            if (port != -1 && port != defaultPort) {
                origin += ":" + port;
            }
            return new ModelOrigin(uri, origin, path.replaceFirst("/$", ""));
        } catch (IllegalArgumentException | NullPointerException failure) {
            throw invalid();
        }
    }

    InetAddress[] resolve(Set<String> allowedOrigins) {
        boolean explicitlyAllowed = allowedOrigins.contains(origin);
        if (!explicitlyAllowed && !"https".equalsIgnoreCase(uri.getScheme())) {
            throw invalid();
        }
        try {
            InetAddress[] addresses = InetAddress.getAllByName(uri.getHost());
            for (InetAddress address : addresses) {
                if (!publicAddress(address) && (!explicitlyAllowed || !privateAddress(address))) {
                    throw invalid();
                }
            }
            return addresses;
        } catch (UnknownHostException failure) {
            throw invalid();
        }
    }

    private static boolean privateAddress(InetAddress address) {
        if (address.isLoopbackAddress() || address.isSiteLocalAddress()
                && address.getAddress().length == 4) {
            return true;
        }
        byte[] bytes = address.getAddress();
        return bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc
                // AWS IPv6 instance metadata.
                && !"fd00:ec2:0:0:0:0:0:254".equals(address.getHostAddress());
    }

    private static boolean publicAddress(InetAddress address) {
        byte[] bytes = address.getAddress();
        int first = bytes[0] & 255;
        int second = bytes[1] & 255;
        int third = bytes[2] & 255;
        if (bytes.length == 16) {
            // Global unicast only. Exclude transition, documentation and special-purpose ranges.
            return (first & 0xe0) == 0x20
                    && !(first == 0x20 && second == 0x02)
                    && !(first == 0x20 && second == 0x01 && (third < 2
                    || third == 0x0d && (bytes[3] & 255) == 0xb8))
                    && !(first == 0x3f && second == 0xff);
        }
        return !privateAddress(address) && first != 0 && first < 224
                && !(first == 169 && second == 254)
                && !(first == 100 && second >= 64 && second <= 127)
                && !(first == 192 && second == 0 && (third == 0 || third == 2))
                && !(first == 192 && second == 88 && third == 99)
                && !(first == 198 && (second == 18 || second == 19
                        || second == 51 && third == 100))
                && !(first == 203 && second == 0 && third == 113)
                && !("168.63.129.16".equals(address.getHostAddress()));
    }

    static ApiException invalid() {
        return new ApiException(400, "模型服务地址或配置无效");
    }
}

package ai.metermind.webhook;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

/** Stops webhooks from being aimed at internal services (server-side request forgery). */
public final class UrlGuard {
    private UrlGuard() {}

    public static URI check(String url, boolean allowPrivate) {
        URI uri = URI.create(url);
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equals("https") || (allowPrivate && scheme.equals("http")))) {
            throw new IllegalArgumentException("Only https URLs are allowed");
        }
        if (uri.getHost() == null || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("URL needs a host and may not contain credentials");
        }
        try {
            for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
                if (!allowPrivate && !isPublic(address)) {
                    throw new IllegalArgumentException("The address is not publicly routable");
                }
            }
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("The host cannot be resolved");
        }
        return uri;
    }

    static boolean isPublic(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()
                || a.isMulticastAddress()) {
            return false;
        }
        byte[] b = a.getAddress();
        if (a instanceof Inet4Address) {
            int first = b[0] & 0xff, second = b[1] & 0xff;
            return first != 0 && first < 224 && !(first == 100 && second >= 64 && second <= 127)
                    && !(first == 198 && (second == 18 || second == 19)) && !(first == 192 && second == 0);
        }
        // IPv6: only global unicast (2000::/3), excluding 6to4 which can embed private IPv4.
        return a instanceof Inet6Address && (b[0] & 0xe0) == 0x20 && !(b[0] == 0x20 && b[1] == 0x02);
    }
}

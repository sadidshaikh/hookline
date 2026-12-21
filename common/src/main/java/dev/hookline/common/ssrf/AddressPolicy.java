package dev.hookline.common.ssrf;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Decides which addresses Hookline may send webhooks to (SSRF protection, docs/04-low-level-design.md §4.8).
 *
 * <p>Without this, a tenant could register {@code http://169.254.169.254/...} (the cloud metadata service) or
 * {@code http://10.0.0.5:5432} and make Hookline's workers call internal systems for them.
 *
 * <p>The check runs on <b>resolved addresses</b>, never on the host name: a name like {@code evil.example.com}
 * can point at {@code 127.0.0.1}. It runs twice: when an endpoint is registered ({@link UrlValidator}), and inside
 * the worker's DNS resolver on every call, so the addresses checked are exactly the ones connected to
 * (no DNS rebinding window between check and connect).
 */
public final class AddressPolicy {

    private static final List<Cidr> BLOCKED_IPV4 = cidrs(
            "0.0.0.0/8",        // "this network"
            "10.0.0.0/8",       // private
            "100.64.0.0/10",    // carrier-grade NAT
            "127.0.0.0/8",      // loopback
            "169.254.0.0/16",   // link-local, includes cloud metadata 169.254.169.254
            "172.16.0.0/12",    // private
            "192.0.0.0/24",     // IETF protocol assignments
            "192.168.0.0/16",   // private
            "198.18.0.0/15",    // benchmarking
            "224.0.0.0/4",      // multicast
            "240.0.0.0/4");     // reserved, includes broadcast 255.255.255.255

    private static final List<Cidr> BLOCKED_IPV6 = cidrs(
            "::/128",           // unspecified
            "::1/128",          // loopback
            "fc00::/7",         // unique local (private)
            "fe80::/10",        // link-local
            "ff00::/8");        // multicast

    /*
     * IPv6 forms that carry an IPv4 address inside them. Connecting to one reaches the embedded IPv4 address,
     * so the embedded address is checked against the IPv4 list: ::ffff:127.0.0.1 must be as blocked as 127.0.0.1.
     * (Java turns most mapped addresses into Inet4Address, but Inet6Address.getByAddress keeps them as 16 bytes.)
     * The mapped range is built from bytes because Java would parse the literal "::ffff:0:0" as IPv4 0.0.0.0.
     */
    private static final Cidr IPV4_MAPPED = new Cidr(
            new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF, 0, 0, 0, 0}, 96, "::ffff:0:0/96");
    private static final Cidr NAT64 = Cidr.parse("64:ff9b::/96");

    private final Set<String> allowedHosts;

    /**
     * @param allowedHosts host names that skip the address check. Empty in production. In local and benchmark
     *                     runs it lists the mock-receiver hosts, which live on private Docker networks.
     */
    public AddressPolicy(Set<String> allowedHosts) {
        this.allowedHosts = allowedHosts.stream().map(AddressPolicy::normalizeHost).collect(Collectors.toUnmodifiableSet());
    }

    /** The production policy: no exceptions. */
    public static AddressPolicy strict() {
        return new AddressPolicy(Set.of());
    }

    /** True if {@code host} is on the allow-list, so its addresses are not checked. */
    public boolean isAllowedHost(String host) {
        return !allowedHosts.isEmpty() && allowedHosts.contains(normalizeHost(host));
    }

    /**
     * Checks every address a host resolved to. One blocked address is enough to refuse the host: an attacker
     * could otherwise return one public and one internal address and hope the client picks the internal one.
     *
     * @throws BlockedAddressException if the host is not allow-listed and any address is blocked
     * @throws UnknownHostException    if there are no addresses
     */
    public void check(String host, InetAddress[] addresses) throws UnknownHostException {
        if (isAllowedHost(host)) {
            return;
        }
        if (addresses == null || addresses.length == 0) {
            throw new UnknownHostException("No addresses for " + host);
        }
        for (InetAddress address : addresses) {
            Optional<Cidr> range = blockedRange(address);
            if (range.isPresent()) {
                throw new BlockedAddressException(host, address.getHostAddress(), range.get().toString());
            }
        }
    }

    /** True if this single address is in a blocked range. */
    public static boolean isBlocked(InetAddress address) {
        return blockedRange(address).isPresent();
    }

    static Optional<Cidr> blockedRange(InetAddress address) {
        byte[] bytes = address.getAddress();
        if (address instanceof Inet4Address) {
            return firstMatch(BLOCKED_IPV4, bytes);
        }
        if (IPV4_MAPPED.contains(bytes) || NAT64.contains(bytes)) {
            byte[] embedded = Arrays.copyOfRange(bytes, 12, 16);
            return firstMatch(BLOCKED_IPV4, embedded);
        }
        return firstMatch(BLOCKED_IPV6, bytes);
    }

    private static Optional<Cidr> firstMatch(List<Cidr> ranges, byte[] bytes) {
        for (Cidr range : ranges) {
            if (range.contains(bytes)) {
                return Optional.of(range);
            }
        }
        return Optional.empty();
    }

    private static List<Cidr> cidrs(String... values) {
        return Arrays.stream(values).map(Cidr::parse).toList();
    }

    /** Lower case, without IPv6 brackets or a trailing dot ({@code Example.COM.} and {@code example.com} are one host). */
    static String normalizeHost(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        if (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        return h;
    }
}

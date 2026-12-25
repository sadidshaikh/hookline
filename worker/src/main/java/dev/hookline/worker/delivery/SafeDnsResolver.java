package dev.hookline.worker.delivery;

import dev.hookline.common.ssrf.AddressPolicy;
import dev.hookline.common.ssrf.HostResolver;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;

/**
 * ★ The DNS resolver of the webhook HTTP client: resolves a receiver's host and refuses it if <b>any</b> address it
 * resolved to is internal (docs/04-low-level-design.md §4.8).
 *
 * <p><b>Why here and not only when the endpoint is created.</b> {@code api} checks the URL at creation time, but DNS
 * can change afterwards (DNS rebinding): the host answers with a public address when it is checked and with
 * {@code 169.254.169.254} (cloud metadata) or {@code 10.x} when the worker connects. The fix is to check the
 * <i>same</i> answer the connection uses. HttpClient connects only to the addresses this resolver returns, so the
 * check and the connection can't disagree.
 *
 * <p><b>Why one bad address blocks the whole host.</b> If a host resolves to one public and one internal address,
 * the client may try the internal one (in order, or after the first fails). Filtering out the bad ones would still
 * let an attacker steer which address is used; refusing the host leaves nothing to steer.
 *
 * <p><b>What must stay true for this to hold</b> (checked against HttpClient 5.6):
 * <ul>
 *   <li>The connection operator calls {@link #resolve(String, int)} for every new connection. It skips the
 *       resolver only for an {@code HttpHost} built with an {@code InetAddress}, which this code never does
 *       (requests are built from URIs).</li>
 *   <li>IP literals ({@code http://10.0.0.1/}) also go through here: {@code InetAddress.getAllByName} returns them
 *       without a lookup, and the policy checks them like any other address.</li>
 *   <li>No proxy is configured (a proxy would do its own DNS).</li>
 *   <li>Redirects are off, so a receiver can't bounce the call to an internal URL.</li>
 * </ul>
 *
 * <p>The thrown {@code BlockedAddressException} is an {@code UnknownHostException}, so HttpClient treats it as a
 * connect failure and nothing is sent; {@code ResultClassifier} turns it into outcome {@code BLOCKED}.
 */
public final class SafeDnsResolver implements DnsResolver {

    private final AddressPolicy policy;
    private final HostResolver resolver;

    public SafeDnsResolver(AddressPolicy policy, HostResolver resolver) {
        this.policy = policy;
        this.resolver = resolver;
    }

    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
        InetAddress[] addresses = resolver.resolve(host);
        policy.check(host, addresses); // throws BlockedAddressException if any address is blocked
        return addresses;
    }

    /** The method HttpClient 5.6 actually calls when connecting. Defined explicitly so it can't bypass the check. */
    @Override
    public List<InetSocketAddress> resolve(String host, int port) throws UnknownHostException {
        InetAddress[] addresses = resolve(host);
        List<InetSocketAddress> result = new ArrayList<>(addresses.length);
        for (InetAddress address : addresses) {
            result.add(new InetSocketAddress(address, port));
        }
        return result;
    }

    /** Only used for Kerberos/SPNEGO authentication, which is disabled; delegated for completeness. */
    @Override
    public String resolveCanonicalHostname(String host) throws UnknownHostException {
        return SystemDefaultDnsResolver.INSTANCE.resolveCanonicalHostname(host);
    }
}

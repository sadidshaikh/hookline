package dev.hookline.common.ssrf;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Locale;

/**
 * Validates an endpoint URL when it is registered or changed (FR-16), so tenants get a clear error up front
 * instead of a delivery that dies later. It is a first line of defence only: DNS can change after this check,
 * which is why the worker checks the addresses again on every call.
 *
 * <p>Rules: absolute URL; scheme {@code https} ({@code http} only when allowed, for local runs); a host;
 * no user info ({@code https://user:pass@host} would put credentials in our logs and is a classic way to
 * disguise the real host); a valid port; every address the host resolves to passes {@link AddressPolicy}.
 */
public final class UrlValidator {

    static final int MAX_LENGTH = 2048;

    private final AddressPolicy policy;
    private final boolean allowHttp;
    private final HostResolver resolver;

    public UrlValidator(AddressPolicy policy, boolean allowHttp, HostResolver resolver) {
        this.policy = policy;
        this.allowHttp = allowHttp;
        this.resolver = resolver;
    }

    /** Production settings: strict policy, https only, system DNS. */
    public static UrlValidator strict() {
        return new UrlValidator(AddressPolicy.strict(), false, HostResolver.system());
    }

    /**
     * @return the parsed URI
     * @throws InvalidEndpointUrlException with a tenant-facing reason if the URL is refused
     */
    public URI validate(String url) {
        if (url == null || url.isBlank()) {
            throw new InvalidEndpointUrlException("URL is required");
        }
        if (url.length() > MAX_LENGTH) {
            throw new InvalidEndpointUrlException("URL is longer than " + MAX_LENGTH + " characters");
        }
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw new InvalidEndpointUrlException("URL is not valid: " + e.getReason());
        }

        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        boolean schemeOk = scheme.equals("https") || (allowHttp && scheme.equals("http"));
        if (!schemeOk) {
            throw new InvalidEndpointUrlException(allowHttp ? "URL must use https or http" : "URL must use https");
        }
        if (uri.getRawUserInfo() != null) {
            throw new InvalidEndpointUrlException("URL must not contain a user name or password");
        }
        // getHost() is null when the authority is not a valid server name (e.g. "https://exa_mple.com").
        String host = uri.getHost();
        if (host == null || host.isEmpty()) {
            throw new InvalidEndpointUrlException("URL must have a valid host");
        }
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw new InvalidEndpointUrlException("URL port is out of range");
        }

        if (policy.isAllowedHost(host)) {
            return uri;
        }
        String lookupHost = AddressPolicy.normalizeHost(host);
        try {
            InetAddress[] addresses = resolver.resolve(lookupHost);
            policy.check(host, addresses);
        } catch (BlockedAddressException e) {
            throw new InvalidEndpointUrlException("URL points to a private or reserved address", e);
        } catch (UnknownHostException e) {
            throw new InvalidEndpointUrlException("URL host does not resolve", e);
        }
        return uri;
    }
}

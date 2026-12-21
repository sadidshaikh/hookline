package dev.hookline.common.ssrf;

import java.net.UnknownHostException;

/**
 * A host resolved to an address Hookline must not call. It extends {@link UnknownHostException} on purpose:
 * Apache HttpClient's {@code DnsResolver} may only throw that type, so the worker's resolver can throw this
 * from inside the HTTP client, and the result classifier can still tell it apart (outcome {@code BLOCKED})
 * from a host that simply does not exist.
 */
public class BlockedAddressException extends UnknownHostException {

    public BlockedAddressException(String host, String address, String range) {
        super("Host " + host + " resolves to blocked address " + address + " (" + range + ")");
    }
}

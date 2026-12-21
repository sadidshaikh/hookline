package dev.hookline.common.ssrf;

import java.net.InetAddress;
import java.net.UnknownHostException;

/** Resolves a host name to its addresses. An interface so the DNS lookup can be replaced where needed. */
@FunctionalInterface
public interface HostResolver {

    InetAddress[] resolve(String host) throws UnknownHostException;

    /** The JVM's resolver. An IP literal is returned as is, without a DNS lookup. */
    static HostResolver system() {
        return InetAddress::getAllByName;
    }
}

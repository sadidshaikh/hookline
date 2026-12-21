package dev.hookline.common.ssrf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AddressPolicyTest {

    @ParameterizedTest
    @ValueSource(strings = {
            // first and last address of each blocked IPv4 range
            "0.0.0.0", "0.255.255.255",
            "10.0.0.0", "10.255.255.255",
            "100.64.0.0", "100.127.255.255",
            "127.0.0.1", "127.255.255.255",
            "169.254.0.0", "169.254.169.254", "169.254.255.255",
            "172.16.0.0", "172.31.255.255",
            "192.0.0.0", "192.0.0.255",
            "192.168.0.0", "192.168.255.255",
            "198.18.0.0", "198.19.255.255",
            "224.0.0.0", "239.255.255.255",
            "240.0.0.0", "255.255.255.255",
            // IPv6
            "::", "::1", "fc00::", "fdff:ffff::1", "fe80::", "febf:ffff::1", "ff00::", "ff02::1",
            // IPv4 hidden inside IPv6
            "::ffff:127.0.0.1", "::ffff:10.0.0.1", "::ffff:169.254.169.254",
            "64:ff9b::7f00:1", "64:ff9b::a9fe:a9fe",
    })
    void blocksPrivateAndReservedAddresses(String address) {
        assertThat(AddressPolicy.isBlocked(InetAddress.ofLiteral(address))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // public addresses, including the ones right next to blocked ranges
            "8.8.8.8", "1.1.1.1", "93.184.215.14",
            "1.0.0.0", "9.255.255.255", "11.0.0.0",
            "100.63.255.255", "100.128.0.0",
            "126.255.255.255", "128.0.0.0",
            "169.253.255.255", "169.255.0.0",
            "172.15.255.255", "172.32.0.0",
            "192.0.1.0", "192.167.255.255", "192.169.0.0",
            "198.17.255.255", "198.20.0.0",
            "223.255.255.255",
            "2606:4700:4700::1111", "2001:4860:4860::8888", "fec0::1",
            "::ffff:8.8.8.8", "64:ff9b::808:808",
    })
    void allowsPublicAddresses(String address) {
        assertThat(AddressPolicy.isBlocked(InetAddress.ofLiteral(address))).isFalse();
    }

    @Test
    void blocksMappedAddressKeptAsSixteenBytes() throws Exception {
        // InetAddress.ofLiteral turns ::ffff:127.0.0.1 into an Inet4Address, but this factory keeps 16 bytes.
        byte[] mapped = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF, 127, 0, 0, 1};
        InetAddress address = Inet6Address.getByAddress(null, mapped, -1);

        assertThat(address).isInstanceOf(Inet6Address.class);
        assertThat(AddressPolicy.isBlocked(address)).isTrue();
    }

    @Test
    void oneBlockedAddressRefusesTheWholeHost() {
        InetAddress[] addresses = {InetAddress.ofLiteral("8.8.8.8"), InetAddress.ofLiteral("10.0.0.1")};

        assertThatThrownBy(() -> AddressPolicy.strict().check("rebind.example", addresses))
                .isInstanceOf(BlockedAddressException.class)
                .hasMessageContaining("10.0.0.1")
                .hasMessageContaining("10.0.0.0/8");
    }

    @Test
    void blockedAddressIsAnUnknownHostExceptionForHttpClient() {
        assertThat(UnknownHostException.class).isAssignableFrom(BlockedAddressException.class);
    }

    @Test
    void publicAddressesPass() {
        InetAddress[] addresses = {InetAddress.ofLiteral("8.8.8.8"), InetAddress.ofLiteral("2606:4700:4700::1111")};
        assertThatCode(() -> AddressPolicy.strict().check("public.example", addresses)).doesNotThrowAnyException();
    }

    @Test
    void noAddressesIsUnknownHostNotBlocked() {
        assertThatThrownBy(() -> AddressPolicy.strict().check("empty.example", new InetAddress[0]))
                .isInstanceOf(UnknownHostException.class)
                .isNotInstanceOf(BlockedAddressException.class);
    }

    @Test
    void allowListedHostSkipsTheCheckIgnoringCaseAndTrailingDot() {
        AddressPolicy local = new AddressPolicy(Set.of("Mock-Receiver"));
        InetAddress[] dockerAddress = {InetAddress.ofLiteral("172.18.0.5")};

        assertThatCode(() -> local.check("mock-receiver.", dockerAddress)).doesNotThrowAnyException();
        assertThat(local.isAllowedHost("MOCK-RECEIVER")).isTrue();
        assertThatThrownBy(() -> local.check("other-host", dockerAddress)).isInstanceOf(BlockedAddressException.class);
    }

    @Test
    void strictPolicyAllowsNoHost() {
        assertThat(AddressPolicy.strict().isAllowedHost("localhost")).isFalse();
    }
}

package dev.hookline.common.ssrf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class CidrTest {

    @ParameterizedTest(name = "{0} contains {1}: {2}")
    @CsvSource({
            "10.0.0.0/8,      10.255.255.255,  true",
            "10.0.0.0/8,      11.0.0.0,        false",
            "100.64.0.0/10,   100.127.255.255, true",   // prefix not on a byte boundary
            "100.64.0.0/10,   100.128.0.0,     false",
            "172.16.0.0/12,   172.31.0.1,      true",
            "172.16.0.0/12,   172.32.0.1,      false",
            "0.0.0.0/0,       8.8.8.8,         true",
            "1.2.3.4/32,      1.2.3.4,         true",
            "1.2.3.4/32,      1.2.3.5,         false",
            "fc00::/7,        fdff::1,         true",
            "fc00::/7,        fe00::1,         false",
            "fe80::/10,       febf::1,         true",
            "fe80::/10,       fec0::1,         false",
    })
    void containsRespectsPrefixBits(String cidr, String address, boolean expected) {
        assertThat(Cidr.parse(cidr).contains(InetAddress.ofLiteral(address).getAddress())).isEqualTo(expected);
    }

    @Test
    void ipv4RangeNeverMatchesIpv6Address() {
        assertThat(Cidr.parse("0.0.0.0/0").contains(InetAddress.ofLiteral("2606:4700::1").getAddress())).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.0.0.0", "10.0.0.0/33", "::/129", "10.0.0.0/-1", "example.com/8", "10.0.0.0/x"})
    void rejectsBadInput(String cidr) {
        assertThatThrownBy(() -> Cidr.parse(cidr)).isInstanceOf(IllegalArgumentException.class);
    }
}

package dev.hookline.common.ssrf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class UrlValidatorTest {

    /** Fake DNS, so the tests never touch the network. IP literals resolve to themselves, as in the JVM. */
    private final List<String> lookups = new ArrayList<>();
    private final HostResolver fakeDns = host -> {
        lookups.add(host);
        return switch (host) {
            case "public.example" -> new InetAddress[] {InetAddress.ofLiteral("93.184.215.14")};
            case "internal.example" -> new InetAddress[] {InetAddress.ofLiteral("10.0.0.7")};
            case "rebind.example" -> new InetAddress[] {InetAddress.ofLiteral("93.184.215.14"), InetAddress.ofLiteral("127.0.0.1")};
            default -> {
                try {
                    yield new InetAddress[] {InetAddress.ofLiteral(host)};
                } catch (IllegalArgumentException notALiteral) {
                    throw new UnknownHostException(host);
                }
            }
        };
    };

    private final UrlValidator strict = new UrlValidator(AddressPolicy.strict(), false, fakeDns);
    private final UrlValidator local = new UrlValidator(new AddressPolicy(Set.of("mock-receiver")), true, fakeDns);

    @Test
    void acceptsPublicHttpsUrl() {
        URI uri = strict.validate("https://public.example:8443/hooks/payfast?x=1");
        assertThat(uri.getHost()).isEqualTo("public.example");
        assertThat(uri.getPort()).isEqualTo(8443);
    }

    @Test
    void acceptsUpperCaseScheme() {
        assertThat(strict.validate("HTTPS://public.example/")).isNotNull();
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "http://public.example/                     | must use https",
            "ftp://public.example/                      | must use https",
            "/relative/path                             | must use https",
            "https://user:pw@public.example/            | user name or password",
            "https://user@public.example/               | user name or password",
            "https:///path                              | valid host",
            "https://exa_mple.com/                      | valid host",
            "https://public.example:0/                  | port",
            "https://public.example:70000/              | port",   // java.net.URI accepts it; our range check rejects it
            "not a url                                  | not valid",
            "https://169.254.169.254/latest/meta-data/  | private or reserved",
            "https://127.0.0.1/                         | private or reserved",
            "https://[::1]/                             | private or reserved",
            "https://[::ffff:127.0.0.1]/                | private or reserved",
            "https://internal.example/                  | private or reserved",
            "https://rebind.example/                    | private or reserved",
            "https://does-not-exist.example/            | does not resolve",
    })
    void rejects(String url, String reason) {
        assertThatThrownBy(() -> strict.validate(url))
                .isInstanceOf(InvalidEndpointUrlException.class)
                .hasMessageContaining(reason);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void rejectsMissingUrl(String url) {
        assertThatThrownBy(() -> strict.validate(url))
                .isInstanceOf(InvalidEndpointUrlException.class)
                .hasMessageContaining("required");
    }

    @Test
    void rejectsOverlongUrl() {
        String url = "https://public.example/" + "a".repeat(UrlValidator.MAX_LENGTH);
        assertThatThrownBy(() -> strict.validate(url))
                .isInstanceOf(InvalidEndpointUrlException.class)
                .hasMessageContaining("longer than");
    }

    @Test
    void localModeAllowsHttpAndTheMockReceiverWithoutDns() {
        assertThat(local.validate("http://public.example/")).isNotNull();
        assertThat(local.validate("http://mock-receiver:8090/ok")).isNotNull();
        assertThat(lookups).doesNotContain("mock-receiver");
    }

    @Test
    void localModeStillBlocksOtherPrivateAddresses() {
        assertThatThrownBy(() -> local.validate("http://10.0.0.1/"))
                .isInstanceOf(InvalidEndpointUrlException.class)
                .hasMessageContaining("private or reserved");
    }

    @Test
    void ipv6LiteralIsResolvedWithoutBrackets() {
        strict.validate("https://[2606:4700:4700::1111]/");
        assertThat(lookups).containsExactly("2606:4700:4700::1111");
    }
}

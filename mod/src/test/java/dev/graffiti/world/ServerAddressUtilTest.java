package dev.graffiti.world;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ServerAddressUtilTest {
    @Test
    void normalizesHostnamesPortsAndIpv6MatchingGoServer() {
        assertEquals("mc.example.com:25565", ServerAddressUtil.normalizeForDisplay("MC.Example.COM."));
        assertEquals("play.example.com:25577", ServerAddressUtil.normalizeForDisplay("  play.example.com.:25577 "));
        assertEquals("[::1]:25565", ServerAddressUtil.normalizeForDisplay("[::1]"));
        assertEquals("[2001:db8::1]:25570", ServerAddressUtil.normalizeForDisplay("[2001:DB8::1]:25570"));
        assertEquals("[::1]:25565", ServerAddressUtil.normalizeForDisplay("::1"));
        assertEquals("", ServerAddressUtil.normalizeForDisplay("   "));
    }
}

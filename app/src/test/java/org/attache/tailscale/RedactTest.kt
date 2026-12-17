package org.attache.tailscale

import org.junit.Assert.assertEquals
import org.junit.Test

class RedactTest {
    @Test
    fun `public addresses keep only their ends`() {
        assertEquals("203.•.•.45", Redact.address("203.0.113.45"))
        assertEquals("203.•.•.45:40000", Redact.address("203.0.113.45:40000"))
        assertEquals("[2001:•:9]:41641", Redact.address("[2001:db8::9]:41641"))
        assertEquals("2001:•:9", Redact.address("2001:db8::9"))
    }

    @Test
    fun `tailscale addresses and non-addresses are left alone`() {
        assertEquals("100.101.102.103", Redact.address("100.101.102.103"))
        assertEquals("fd7a:115c:a1e0::1", Redact.address("fd7a:115c:a1e0::1"))
        assertEquals("wlan0", Redact.address("wlan0"))
        assertEquals("", Redact.address(""))
    }

    @Test
    fun `reveal shows everything`() {
        assertEquals("203.0.113.45:40000", Redact.address("203.0.113.45:40000", reveal = true))
        assertEquals("someone@example.com", Redact.email("someone@example.com", reveal = true))
        assertEquals("phone.tail1a2b3c.ts.net", Redact.magicDns("phone.tail1a2b3c.ts.net", reveal = true))
    }

    @Test
    fun `addresses inside a line are each masked`() {
        assertEquals("wlan0 · 192.•.•.4/24 · 2001:•:4/64", Redact.addresses("wlan0 · 192.0.2.4/24 · 2001:db8::4/64"))
        assertEquals("tun0 · 100.64.0.1", Redact.addresses("tun0 · 100.64.0.1"))
    }

    @Test
    fun `email and tailnet domain are masked`() {
        assertEquals("so•••@example.com", Redact.email("someone@example.com"))
        assertEquals("a•••@example.com", Redact.email("ab@example.com"))
        assertEquals("phone.tail•••.ts.net", Redact.magicDns("phone.tail1a2b3c.ts.net"))
        assertEquals("so•••@example.com", Redact.tailnetName("someone@example.com"))
        assertEquals("example.org", Redact.tailnetName("example.org"))
    }
}

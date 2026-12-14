package io.github.dancingmadkefka.panewidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointsTest {
    @Test fun bareHostGetsSchemePortAndPath() {
        assertEquals("http://192.0.2.10:6737/v1/usage", normaliseUrl("192.0.2.10"))
        assertEquals("http://pc.example:6737/v1/usage", normaliseUrl("  pc.example  "))
    }

    @Test fun hostAndPortGetsPath() {
        assertEquals("http://192.0.2.10:8080/v1/usage", normaliseUrl("192.0.2.10:8080"))
    }

    @Test fun fullUrlIsKept() {
        assertEquals("http://192.0.2.10:6737/v1/usage", normaliseUrl("http://192.0.2.10:6737/v1/usage"))
        assertEquals("http://192.0.2.10:6737/custom", normaliseUrl("http://192.0.2.10:6737/custom"))
    }

    @Test fun httpWithoutPortOrPathIsCompleted() {
        assertEquals("http://192.0.2.10:6737/v1/usage", normaliseUrl("http://192.0.2.10/"))
        assertEquals("http://192.0.2.10:6737/v1/usage", normaliseUrl("HTTP://192.0.2.10"))
    }

    @Test fun httpsKeepsItsDefaultPort() {
        assertEquals("https://pane.example/v1/usage", normaliseUrl("https://pane.example"))
    }

    @Test fun ipv6NeedsBrackets() {
        assertEquals("http://[fd7a:115c::1]:6737/v1/usage", normaliseUrl("[fd7a:115c::1]"))
        assertNull(normaliseUrl("fd7a:115c::1"))
    }

    @Test fun rejectsNonAddresses() {
        assertNull(normaliseUrl(""))
        assertNull(normaliseUrl("ftp://192.0.2.10"))
        assertNull(normaliseUrl("not a host"))
        assertNull(normaliseUrl("192.0.2.10:port"))
    }

    @Test fun listSplitsOnLinesCommasAndSpacesAndDeduplicates() {
        val list = parseUrlList("192.0.2.10\n100.64.0.10:6737, 192.0.2.10:6737\r\n\n  http://pc.example/v1/usage ")
        assertEquals(
            listOf(
                "http://192.0.2.10:6737/v1/usage",
                "http://100.64.0.10:6737/v1/usage",
                "http://pc.example:6737/v1/usage",
            ),
            list.urls,
        )
        assertTrue(list.invalid.isEmpty())
    }

    @Test fun listReportsInvalidEntries() {
        val list = parseUrlList("192.0.2.10, ftp://x")
        assertEquals(listOf("http://192.0.2.10:6737/v1/usage"), list.urls)
        assertEquals(listOf("ftp://x"), list.invalid)
    }

    @Test fun connectionNeedsUrlAndToken() {
        assertTrue(Connection(listOf("http://192.0.2.10:6737/v1/usage"), "t").isConfigured)
        assertFalse(Connection(emptyList(), "t").isConfigured)
        assertFalse(Connection(listOf("http://192.0.2.10:6737/v1/usage"), "").isConfigured)
    }
}

package io.github.dancingmadkefka.panewidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageClientTest {
    @Test fun interpretsResponses() {
        assertTrue(interpretResponse(200, "[]", 0) is FetchResult.Ok)
        assertEquals(FetchResult.HttpError(401), interpretResponse(401, null, 0))
        assertEquals(FetchResult.BadResponse, interpretResponse(200, "<html>login</html>", 0))
        assertEquals(FetchResult.BadResponse, interpretResponse(200, "{\"providers\": []}", 0))
    }

    @Test fun errorMessagesTellNetworkFromBadData() {
        assertEquals("Token rejected", FetchResult.HttpError(401).message)
        assertEquals("Pane unavailable", FetchResult.HttpError(502).message)
        assertEquals("Pane unavailable", FetchResult.HttpError(503).message)
        assertEquals("HTTP 404", FetchResult.HttpError(404).message)
        assertEquals("PC unreachable", FetchResult.Unreachable.message)
        assertEquals("Unexpected response", FetchResult.BadResponse.message)
    }

    private val lan = "http://192.0.2.10:6737/v1/usage"
    private val vpn = "http://100.64.0.10:6737/v1/usage"

    @Test fun fallsThroughUnreachableEndpoints() {
        val tried = ArrayList<String>()
        val attempt = fetchFirst(listOf(lan, vpn), null) { url ->
            tried += url
            if (url == lan) FetchResult.Unreachable else interpretResponse(200, "[]", 0)
        }
        assertEquals(listOf(lan, vpn), tried)
        assertEquals(vpn, attempt.url)
        assertTrue(attempt.result is FetchResult.Ok)
    }

    @Test fun stopsWhenTheServerAnswersForItself() {
        for (code in listOf(401, 502, 503)) {
            val tried = ArrayList<String>()
            val attempt = fetchFirst(listOf(lan, vpn), null) { tried += it; FetchResult.HttpError(code) }
            assertEquals(listOf(lan), tried)
            assertEquals(FetchResult.HttpError(code), attempt.result)
        }
    }

    @Test fun keepsTheServersErrorOverALaterTimeout() {
        val attempt = fetchFirst(listOf(lan, vpn), null) { url ->
            if (url == lan) FetchResult.HttpError(404) else FetchResult.Unreachable
        }
        assertEquals(lan, attempt.url)
        assertEquals(FetchResult.HttpError(404), attempt.result)
    }

    @Test fun triesLastGoodEndpointFirst() {
        val tried = ArrayList<String>()
        fetchFirst(listOf(lan, vpn), vpn) { tried += it; FetchResult.Unreachable }
        assertEquals(listOf(vpn, lan), tried)
    }

    @Test fun ignoresPreferredEndpointThatIsNoLongerConfigured() {
        val tried = ArrayList<String>()
        fetchFirst(listOf(lan), vpn) { tried += it; FetchResult.Unreachable }
        assertEquals(listOf(lan), tried)
    }
}

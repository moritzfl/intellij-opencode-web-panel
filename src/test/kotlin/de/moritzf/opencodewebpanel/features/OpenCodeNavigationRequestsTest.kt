package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeNavigationRequestsTest {
    private val service =
        OpenCodeServerConnection(
            "http://127.0.0.1:4096",
            "fixture",
            "2.6.4",
            OpenCodeWireProtocol.V2_CLI,
            1,
            0,
            browserUrl = "http://ocwp-abc.localhost:4096",
        )
    private var connection: OpenCodeServerConnection? = service
    private var url = "${service.browserUrl}/?session=ses_first"
    private var revision = 1L
    private var disposed = false
    private var parked: String? = null
    private val requests =
        OpenCodeNavigationRequests({ url }, { connection }, { revision }, { disposed }, { parked })

    @Test
    fun latestRequestWinsAcrossEditorProjectViewAndDiffLookups() {
        val first = checkNotNull(requests.begin())
        val second = checkNotNull(requests.begin())
        assertFalse(first.isCurrent())
        assertTrue(second.isCurrent())
        revision++
        assertFalse(second.isCurrent())
        val third = checkNotNull(requests.begin())
        url = "${service.browserUrl}/?session=ses_next"
        assertFalse(third.isCurrent())
        val fourth = checkNotNull(requests.begin())
        connection = service.copy(generation = 2)
        assertFalse(fourth.isCurrent())
        val fifth = checkNotNull(requests.begin())
        disposed = true
        assertFalse(fifth.isCurrent())
        assertNull(requests.begin())
    }

    @Test
    fun onlyTheCurrentProjectOriginOrExplicitlyParkedDocumentMayNavigate() {
        url = service.url
        assertNull(requests.begin())
        url = service.browserUrl
        val paired = checkNotNull(requests.begin())
        connection = null
        assertFalse(paired.isCurrent())
        assertNull(requests.begin())
        parked = service.url
        assertNull(requests.begin())
        url = service.url
        val retained = checkNotNull(requests.begin())
        assertTrue(retained.isCurrent())
        parked = null
        assertFalse(retained.isCurrent())
    }
}

package com.harmonyhub.remote

import org.junit.Assert.assertEquals
import org.junit.Test

class HubAddressTest {
    @Test fun bareHostAndPortGetsSchemeAndSlash() =
        assertEquals("http://192.168.1.50:8080/", HubAddress.normalize("192.168.1.50:8080"))

    @Test fun fullUrlIsKept() =
        assertEquals("http://192.168.1.50:8080/", HubAddress.normalize("http://192.168.1.50:8080"))

    @Test fun httpsIsKept() =
        assertEquals("https://hub.local/", HubAddress.normalize("https://hub.local"))

    @Test fun surroundingSpacesAreIgnored() =
        assertEquals("http://hub.local:8080/", HubAddress.normalize("  hub.local:8080  "))

    @Test fun trailingGoPathIsStrippedWhenSaving() {
        assertEquals("http://127.0.0.1:8097/", HubAddress.normalize("http://127.0.0.1:8097/go/"))
        assertEquals("http://127.0.0.1:8097/", HubAddress.normalize("127.0.0.1:8097/go"))
    }

    @Test fun hostnameEndingInGoIsLeftAlone() {
        assertEquals("http://hubgo/", HubAddress.normalize("hubgo"))
        assertEquals("http://hub.go/", HubAddress.normalize("http://hub.go/"))
    }

    @Test fun entryUrlAddsGo() {
        assertEquals("http://192.168.1.50:8080/go/", HubAddress.entryUrl("http://192.168.1.50:8080/"))
        assertEquals("http://192.168.1.50:8080/go/", HubAddress.entryUrl("http://192.168.1.50:8080"))
    }

    @Test fun entryUrlDoesNotDoubleGo() =
        assertEquals("http://192.168.1.50:8080/go/", HubAddress.entryUrl("http://192.168.1.50:8080/go/"))

    @Test fun entryUrlKeepsAnExistingPath() =
        assertEquals("http://host/hub/go/", HubAddress.entryUrl("http://host/hub/"))

    @Test fun labelDropsSchemeAndSlash() {
        assertEquals("192.168.1.50:8080", HubAddress.label("http://192.168.1.50:8080/"))
        assertEquals("", HubAddress.label(null))
    }

    @Test fun titleIsTheHubNameWhenThereIsOne() =
        assertEquals("Living Room", HubAddress.title("  Living Room ", "http://192.168.1.50:8080/"))

    @Test fun titleFallsBackToTheAddress() {
        assertEquals("192.168.1.50:8080", HubAddress.title(null, "http://192.168.1.50:8080/"))
        assertEquals("192.168.1.50:8080", HubAddress.title("   ", "http://192.168.1.50:8080/"))
        assertEquals("", HubAddress.title(null, null))
    }

    @Test fun titleDropsControlCharactersAndIsCapped() {
        assertEquals("Den", HubAddress.title("D\ten\n", null))
        assertEquals(HubAddress.NAME_MAX, HubAddress.title("x".repeat(100), null).length)
    }

    @Test fun findHubTriesTheRestOfThePhonesSlash24() {
        val hosts = HubFinder.subnetHosts("192.168.7.42")
        assertEquals(253, hosts.size)
        assertEquals("192.168.7.1", hosts.first())
        assertEquals("192.168.7.254", hosts.last())
        assertEquals(false, "192.168.7.42" in hosts)
        assertEquals(true, hosts.all { it.startsWith("192.168.7.") })
    }

    @Test fun findHubTriesNothingWithoutAnIpv4Address() {
        for (bad in listOf("", "fe80::1", "192.168.1", "192.168.1.256", "a.b.c.d")) {
            assertEquals(bad, emptyList<String>(), HubFinder.subnetHosts(bad))
        }
    }

    @Test fun findHubKeepsOnlyAHubsAnswer() {
        assertEquals(true, HubFinder.isHub("""{"platform":"Harmony Hub"}"""))
        assertEquals(true, HubFinder.isHub("""{"role":"","platform":"Harmony Hub (test)"}"""))
        for (other in listOf("", "<html>Harmony Hub</html>", "[]", "{}", """{"platform":"Other"}""",
            """{"platform":"My Harmony Hub"}""", """{"platform":7}""", """{"platform":null}""")) {
            assertEquals(other, false, HubFinder.isHub(other))
        }
    }

    @Test fun findHubListsEveryHubInAddressOrder() {
        val hosts = HubFinder.subnetHosts("10.0.0.5")
        assertEquals(listOf("10.0.0.2", "10.0.0.200"), HubFinder.search(hosts) { it == "10.0.0.200" || it == "10.0.0.2" })
        assertEquals(emptyList<String>(), HubFinder.search(hosts) { false })
        assertEquals(listOf("10.0.0.9"), HubFinder.search(hosts) { if (it == "10.0.0.3") throw SecurityException() else it == "10.0.0.9" })
    }
}

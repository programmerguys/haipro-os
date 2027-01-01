package org.agentos.agent.live.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class LocalEndpointTest {
    @Test fun whatTheUserTypesBecomesABaseUrl() {
        val url = "http://192.168.1.4:18082/v1"
        assertEquals(url, LocalEndpoint.DEFAULT)
        for (typed in listOf(url, " $url/ ", "192.168.1.4:18082", "192.168.1.4:18082/v1", "$url/chat/completions", "$url?a=b#c")) {
            assertEquals(typed, url, LocalEndpoint.url(typed))
        }
        assertEquals("https://mac.tail1234.ts.net/v1", LocalEndpoint.url("https://mac.tail1234.ts.net"))
        assertEquals("http://10.0.0.2/api/v1", LocalEndpoint.url("10.0.0.2/api/v1"))
    }

    @Test fun onlyTheUsersOwnNetworksCount() {
        for (near in listOf("10.1.2.3", "172.16.0.9", "192.168.0.1", "100.64.0.1", "100.127.255.254", "127.0.0.1", "[fd7a:115c:a1e0::1]", "mac", "mac.local", "mac.tail1234.ts.net")) {
            assertTrue(near, LocalEndpoint.url(near) != null)
        }
        for (far in listOf("8.8.8.8", "100.63.0.1", "100.128.0.1", "172.32.0.1", "[2001:4860:4860::8888]", "example.com", "local.example.com", "192.168.1.4.example.com")) {
            assertNull(far, LocalEndpoint.url(far))
        }
        for (wrong in listOf("", "http://", "ftp://192.168.1.4", "http://me:secret@192.168.1.4/v1", "192.168.1.4:99999")) {
            assertNull(wrong, LocalEndpoint.url(wrong))
        }
    }

    @Test fun aNameThatLeadsOutOfTheNetworkIsNotFollowed() {
        val (client, url) = LocalEndpoint.client("http://mac.local:18082/v1") { listOf(InetAddress.getByName("8.8.8.8"), InetAddress.getByName("192.168.1.4")) }
        assertEquals("http://localhost:18082/v1", url.toString())
        assertEquals(listOf("192.168.1.4"), client.dns.lookup("localhost").map { it.hostAddress })
        val far = LocalEndpoint.client("http://mac.local:18082/v1") { listOf(InetAddress.getByName("8.8.8.8")) }.first
        assertThrows(UnknownHostException::class.java) { far.dns.lookup("localhost") }
    }

    @Test fun anEncryptedAddressIsAskedUnderItsOwnName() {
        assertEquals("https://mac.tail1234.ts.net/v1", LocalEndpoint.client("https://mac.tail1234.ts.net/v1").second.toString())
    }
}

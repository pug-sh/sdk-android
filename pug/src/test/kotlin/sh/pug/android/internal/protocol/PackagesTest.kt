package sh.pug.android.internal.protocol

import kotlin.test.Test
import kotlin.test.assertEquals

class PackagesTest {
    @Test
    fun `packageOf reads the package from an RPC path`() {
        assertEquals("sdk.events.v1", packageOf("/sdk.events.v1.EventsService/BatchCreate"))
        assertEquals("public.protocol.v1", packageOf("/public.protocol.v1.ProtocolService/CheckCompatibility"))
    }

    @Test
    fun `REQUIRES names exactly the packages the transport calls`() {
        assertEquals(setOf(EVENTS, PROFILES), REQUIRES.keys)
    }
}

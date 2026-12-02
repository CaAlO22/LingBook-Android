package com.lingji.core.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncProtocolTest {

    @Test
    fun `missing or invalid server version normalizes to legacy`() {
        assertEquals(SyncProtocol.LEGACY_SCHEMA_VERSION, SyncProtocol.normalizeServerVersion(null))
        assertEquals(SyncProtocol.LEGACY_SCHEMA_VERSION, SyncProtocol.normalizeServerVersion(0))
        assertEquals(SyncProtocol.LEGACY_SCHEMA_VERSION, SyncProtocol.normalizeServerVersion(-3))
        assertEquals(4, SyncProtocol.normalizeServerVersion(4))
    }

    @Test
    fun `server must be at least client schema version`() {
        assertFalse(SyncProtocol.isServerCompatible(3))
        assertTrue(SyncProtocol.isServerCompatible(SyncProtocol.SCHEMA_VERSION))
        assertTrue(SyncProtocol.isServerCompatible(SyncProtocol.SCHEMA_VERSION + 1))
    }
}

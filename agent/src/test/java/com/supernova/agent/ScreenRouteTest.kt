package com.supernova.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenRouteTest {
    @Test fun virtualRequiresPorterEvenOnOlderPhones() {
        for (api in listOf(33, 34)) {
            val offline = ScreenRoute(TargetScreen.VIRTUAL, api, porterConnected = false)
            assertTrue(offline.virtual)
            assertTrue(offline.needsPorterStart)
            assertTrue(offline.image)
            val online = ScreenRoute(TargetScreen.VIRTUAL, api, porterConnected = true)
            assertFalse(online.needsPorterStart)
            assertTrue(online.approvedImages(samePorter = true))
        }
    }

    @Test fun phoneNeverStartsPorterOrAddsImagesAfterConsent() {
        val offline = ScreenRoute(TargetScreen.PHONE, 34, porterConnected = false)
        assertFalse(offline.needsPorterStart)
        assertFalse(offline.image)
        assertFalse(offline.approvedImages(samePorter = false))
        val unsupported = ScreenRoute(TargetScreen.PHONE, 33, porterConnected = true)
        assertFalse(unsupported.needsPorterStart)
        assertFalse(unsupported.image)
        assertFalse(unsupported.approvedImages(samePorter = true))
    }

    @Test fun phoneImageConsentIsBoundToTheConnectedPorter() {
        val connected = ScreenRoute(TargetScreen.PHONE, 34, porterConnected = true)
        assertFalse(connected.virtual)
        assertFalse(connected.needsPorterStart)
        assertTrue(connected.image)
        assertTrue(connected.approvedImages(samePorter = true))
        assertFalse(connected.approvedImages(samePorter = false))
    }
}

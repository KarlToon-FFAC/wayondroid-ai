package com.hexadecinull.vineos.pip

import com.hexadecinull.vineos.pip.PictureInPictureHelper.AspectRatio
import com.hexadecinull.vineos.pip.PictureInPictureHelper.Availability
import com.hexadecinull.vineos.pip.PictureInPictureHelper.EnterResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureInPictureHelperTest {
    private val min = 1.0 / PictureInPictureHelper.MAX_ASPECT
    private val max = PictureInPictureHelper.MAX_ASPECT

    private fun assertLegal(a: AspectRatio) {
        assertTrue("numerator positive", a.numerator > 0)
        assertTrue("denominator positive", a.denominator > 0)
        assertTrue("ratio ${a.value} >= $min", a.value >= min - 1e-9)
        assertTrue("ratio ${a.value} <= $max", a.value <= max + 1e-9)
    }

    @Test
    fun portraitGuestKeepsItsRatio() {
        val a = PictureInPictureHelper.aspectRatio(1080, 1920)
        assertEquals(AspectRatio(1080, 1920), a)
        assertLegal(a)
    }

    @Test
    fun landscapeGuestKeepsItsRatio() {
        val a = PictureInPictureHelper.aspectRatio(1920, 1080)
        assertEquals(AspectRatio(1920, 1080), a)
        assertLegal(a)
    }

    @Test
    fun squareGuestKeepsItsRatio() {
        assertEquals(AspectRatio(1000, 1000), PictureInPictureHelper.aspectRatio(1000, 1000))
    }

    @Test
    fun tallPhoneScreenWithinLimitIsKept() {
        // 9:20 = 0.45 > 1/2.39 = 0.4184
        val a = PictureInPictureHelper.aspectRatio(1080, 2400)
        assertEquals(AspectRatio(1080, 2400), a)
        assertLegal(a)
    }

    @Test
    fun ultraTallPhoneScreenIsClampedToMinimum() {
        // 9:21 = 0.4286 still legal; 9:22 and taller are not
        assertLegal(PictureInPictureHelper.aspectRatio(1080, 2520))
        val a = PictureInPictureHelper.aspectRatio(1080, 2640)
        assertEquals(AspectRatio(100, 239), a)
        assertLegal(a)
        assertLegal(PictureInPictureHelper.aspectRatio(720, 3200))
    }

    @Test
    fun ultraWideGuestIsClampedToMaximum() {
        val a = PictureInPictureHelper.aspectRatio(3200, 720)
        assertEquals(AspectRatio(239, 100), a)
        assertLegal(a)
        assertLegal(PictureInPictureHelper.aspectRatio(5120, 1080))
    }

    @Test
    fun boundaryRatiosAreAccepted() {
        assertLegal(PictureInPictureHelper.aspectRatio(100, 239))
        assertLegal(PictureInPictureHelper.aspectRatio(239, 100))
        assertEquals(AspectRatio(100, 239), PictureInPictureHelper.aspectRatio(100, 239))
        assertEquals(AspectRatio(239, 100), PictureInPictureHelper.aspectRatio(239, 100))
    }

    @Test
    fun zeroOrNegativeSizesFallBackToSafePortrait() {
        for ((w, h) in listOf(0 to 0, 0 to 1920, 1080 to 0, -1080 to 1920, 1080 to -1920, -1 to -1)) {
            val a = PictureInPictureHelper.aspectRatio(w, h)
            assertEquals("$w x $h", AspectRatio(9, 16), a)
            assertLegal(a)
        }
    }

    @Test
    fun extremeSizesNeverProduceIllegalRatios() {
        for (w in listOf(1, 2, 100, 1080, 100000, Int.MAX_VALUE)) {
            for (h in listOf(1, 2, 100, 2400, 100000, Int.MAX_VALUE)) {
                assertLegal(PictureInPictureHelper.aspectRatio(w, h))
            }
        }
    }

    @Test
    fun availabilityChecksFeatureAndPermission() {
        assertEquals(Availability.AVAILABLE, PictureInPictureHelper.availability(26, true, 0))
        assertEquals(Availability.AVAILABLE, PictureInPictureHelper.availability(36, true, 3))
        assertEquals(Availability.UNSUPPORTED, PictureInPictureHelper.availability(26, false, 0))
        assertEquals(Availability.UNSUPPORTED, PictureInPictureHelper.availability(25, true, 0))
        // MODE_IGNORED = 1, MODE_ERRORED = 2
        assertEquals(Availability.PERMISSION_DENIED, PictureInPictureHelper.availability(30, true, 1))
        assertEquals(Availability.PERMISSION_DENIED, PictureInPictureHelper.availability(30, true, 2))
    }

    @Test
    fun unsupportedDeviceWinsOverPermission() {
        assertEquals(Availability.UNSUPPORTED, PictureInPictureHelper.availability(30, false, 1))
    }

    @Test
    fun fallbackPromptsAreChineseAndOfferSettingsOnlyWhenPermissionDenied() {
        assertNull(PictureInPictureHelper.promptFor(EnterResult.ENTERED))
        val unsupported = PictureInPictureHelper.promptFor(EnterResult.UNSUPPORTED)!!
        assertFalse(unsupported.offerSettings)
        assertTrue(unsupported.message.contains("不支持"))
        val denied = PictureInPictureHelper.promptFor(EnterResult.PERMISSION_DENIED)!!
        assertTrue(denied.offerSettings)
        assertTrue(denied.message.contains("画中画"))
        val failed = PictureInPictureHelper.promptFor(EnterResult.FAILED)!!
        assertNotNull(failed.message)
        assertFalse(failed.offerSettings)
    }

    @Test
    fun settingsFallBackToAppDetails() {
        assertEquals(
            listOf("android.settings.PICTURE_IN_PICTURE_SETTINGS", "android.settings.APPLICATION_DETAILS_SETTINGS"),
            PictureInPictureHelper.settingsActions(),
        )
    }

    @Test
    fun seamlessResizeOnlyFromApi31() {
        assertFalse(PictureInPictureHelper.supportsSeamlessResize(30))
        assertTrue(PictureInPictureHelper.supportsSeamlessResize(31))
    }
}

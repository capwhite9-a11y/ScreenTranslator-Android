package com.screentrans.app.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayToolbarVisibilityTest {
    private val controller = OverlayToolbarVisibilityController()

    private fun toggle() = controller.toggleToolbar(hasRenderableContent = true, readerAttached = false)

    private fun shouldShow(visibleForCapture: Boolean = true) = controller.shouldShowToolbar(
        visibleForCapture, hasRenderableContent = true, readerAttached = false
    )

    private fun startPreview() {
        controller.onInPlaceFrameCommitted(42L)
        assertEquals(true, toggle())
        assertTrue(controller.togglePeekHidden(hasRenderableContent = true))
    }

    @Test fun newFrameStartsHidden() {
        controller.onInPlaceFrameCommitted(42L)
        assertFalse(controller.toolbarUserVisible)
        assertFalse(controller.peekHidden)
        assertFalse(shouldShow())
    }

    @Test fun doubleTapsShowThenHideToolbar() {
        controller.onInPlaceFrameCommitted(42L)
        assertEquals(true, toggle())
        assertTrue(shouldShow())
        assertEquals(false, toggle())
        assertFalse(shouldShow())
    }

    @Test fun missingContentRejectsToggleWithoutChangingState() {
        assertNull(controller.toggleToolbar(hasRenderableContent = false, readerAttached = false))
        assertFalse(controller.toolbarUserVisible)
        startPreview()
        assertNull(controller.toggleToolbar(hasRenderableContent = false, readerAttached = false))
        assertFalse(controller.shouldShowToolbar(true, hasRenderableContent = false, readerAttached = false))
        assertTrue(controller.toolbarUserVisible)
        assertTrue(controller.peekHidden)
    }

    @Test fun readerBlocksDisplayAndToggleWithoutLosingPreview() {
        startPreview()
        assertFalse(controller.shouldShowToolbar(true, hasRenderableContent = true, readerAttached = true))
        assertNull(controller.toggleToolbar(hasRenderableContent = true, readerAttached = true))
        assertTrue(shouldShow())
        assertTrue(controller.peekHidden)
    }

    @Test fun sameFrameModeAndDebugChangesKeepToolbarOpen() {
        controller.onInPlaceFrameCommitted(42L)
        toggle()
        repeat(3) {
            controller.onInPlaceFrameCommitted(42L)
            assertTrue(shouldShow())
            assertFalse(controller.peekHidden)
        }
    }

    @Test fun sameFramePreservesOriginalPreview() {
        startPreview()
        controller.onInPlaceFrameCommitted(42L)
        assertTrue(shouldShow())
        assertTrue(controller.peekHidden)
    }

    @Test fun differentFrameResetsToolbarAndPreview() {
        startPreview()
        controller.onInPlaceFrameCommitted(43L)
        assertFalse(shouldShow())
        assertFalse(controller.peekHidden)
    }

    @Test fun clearResetsBothFlagsAndForgetsFrameId() {
        startPreview()
        controller.onCleared()
        assertFalse(controller.toolbarUserVisible)
        assertFalse(controller.peekHidden)
        toggle()
        controller.onInPlaceFrameCommitted(42L)
        assertFalse(shouldShow())
    }

    @Test fun legacyContentResetsBothFlagsAndForgetsFrameId() {
        startPreview()
        controller.onLegacyContentCommitted()
        assertFalse(shouldShow())
        assertFalse(controller.peekHidden)
        assertEquals(true, toggle())
        controller.onInPlaceFrameCommitted(42L)
        assertFalse(shouldShow())
    }

    @Test fun captureRestoresOpenToolbarAndPreview() {
        startPreview()
        assertFalse(shouldShow(visibleForCapture = false))
        assertTrue(controller.toolbarUserVisible)
        assertTrue(shouldShow(visibleForCapture = true))
        assertTrue(controller.peekHidden)
    }

    @Test fun captureDoesNotOpenHiddenToolbar() {
        controller.onInPlaceFrameCommitted(42L)
        assertFalse(shouldShow(visibleForCapture = false))
        assertFalse(shouldShow(visibleForCapture = true))
        assertFalse(controller.toolbarUserVisible)
    }

    @Test fun hidingToolbarDuringPreviewRestoresTranslation() {
        startPreview()
        assertEquals(false, toggle())
        assertFalse(shouldShow())
        assertFalse(controller.peekHidden)
        assertEquals(true, toggle())
        assertFalse(controller.peekHidden)
    }

    @Test fun previewRequiresContentAndCanBeExitedWithToolbarStillOpen() {
        assertFalse(controller.togglePeekHidden(hasRenderableContent = false))
        startPreview()
        assertTrue(controller.togglePeekHidden(hasRenderableContent = false))
        assertTrue(controller.peekHidden)
        assertFalse(controller.togglePeekHidden(hasRenderableContent = true))
        assertTrue(shouldShow())
    }
}

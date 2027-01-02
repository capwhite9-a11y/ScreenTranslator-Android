package com.screentrans.app.inpaint
import com.screentrans.app.model.*
import org.junit.Assert.*
import org.junit.Test

class DialogueInsetTest {
    private val box = PixelBox(100,100,180,220)
    private val balloon = PixelBox(95,95,185,225)
    private val mask = Mask2D(95,95,90,130,ByteArray(90*130){ -1 })
    private val text = "明天下午一起去图书馆"
    @Test fun holeAndOutsideAreRejected() {
        assertTrue(NearbyCaption.insideMask(mask,box))
        assertFalse(NearbyCaption.insideMask(mask,PixelBox(93,100,130,150)))
        mask.alpha[45*90+40]=0
        assertFalse(NearbyCaption.insideMask(mask,box))
    }
    @Test fun dialogueLeavesRoomAndKeepsEveryCharacter() {
        fun fit(inset:Boolean) = BubbleTypesetter.typeset("明天再见",mask,-1,1.5f,
            {t,s->t.length*s},preferInset=inset)
        val plain=fit(false)
        val tight=fit(true)
        assertTrue(plain.fit && tight.fit)
        assertTrue(tight.fontSizePx < plain.fontSizePx)
        assertTrue(tight.fontSizePx >= plain.fontSizePx * .89f)
        assertEquals("明天再见",tight.lines.joinToString(""){it.text})
    }
    @Test fun tallSpeechStaysNearItsSourceEvenIfOnlyTheBoundingBoxIsAvailable() {
        val screen = PixelBox(0, 0, 400, 500)
        val meta = FrameCaptureMetadata(11, 0, 400, 500, screen)
        val column = PixelBox(153, 132, 180, 238)
        val bounds = PixelBox(118, 108, 216, 266)
        val source = TextRegion("column", 11, "また明日", "また明日", text, sourceBoundsInFrame = column,
            confidence = .95f, translationEngineId = "online_api", role = RegionRole.DIALOGUE)
        for (bubble in listOf(bounds, null)) {
            val item = InPlaceRenderItem(source, column, emptyList(), bubble, null, null, null, 0f, 0, emptyList())
            val result = requireNotNull(NearbyCaption.place(item, ArgbImage(400, 500, IntArray(200000){ -1 }),
                screen, meta, listOfNotNull(column, bubble), 1.5f, { t, s -> t.length * s }, { it * 1.25f }) { true })
            val slot = requireNotNull(result.screenTypesetBox)
            assertNotNull(column.intersect(slot))
            if (bubble != null) assertEquals(slot, slot.intersect(bubble))
            assertEquals(text, result.lines.joinToString("") { it.text })
            assertNull(result.patchArgb)
        }
    }

    @Test fun preferInsideToEmptyMargin() {
        val screen=PixelBox(0,0,400,500)
        val meta=FrameCaptureMetadata(11,0,400,500,screen)
        val r=TextRegion("b",11,"また明日","また明日",text,sourceBoundsInFrame=box,
            confidence=.95f,translationEngineId="online_api",role=RegionRole.DIALOGUE,bubbleMask=mask)
        val item=InPlaceRenderItem(r,box,emptyList(),balloon,null,null,null,0f,0,emptyList())
        val result=requireNotNull(NearbyCaption.place(item,ArgbImage(400,500,IntArray(200000){-1}),
            screen,meta,listOf(box,balloon),1.5f,{t,s->t.length*s},{it*1.25f}){true})
        assertTrue(NearbyCaption.insideMask(mask,requireNotNull(result.screenTypesetBox)))
        assertEquals(text,result.lines.joinToString(""){it.text})
        assertNull(result.patchArgb)
    }
}

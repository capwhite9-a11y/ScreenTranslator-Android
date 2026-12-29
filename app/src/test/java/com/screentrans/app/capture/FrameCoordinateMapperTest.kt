package com.screentrans.app.capture

import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.Point2i
import com.screentrans.app.model.boxToPolygon
import org.junit.Assert.assertEquals
import org.junit.Test

class FrameCoordinateMapperTest {

    @Test
    fun testIdentityMapping_pointBoxPolygonAndOverlayLocal() {
        val meta = FrameCaptureMetadata(
            frameId = 1L,
            timestampMs = 1_000L,
            captureWidth = 1080,
            captureHeight = 2400,
            contentBoundsInFrame = PixelBox(0, 0, 1080, 2400),
            screenWidth = 1080,
            screenHeight = 2400,
            safeScreenBounds = PixelBox(0, 96, 1080, 2280)
        )
        val mapper = FrameCoordinateMapper(meta)
        val box = PixelBox(120, 340, 560, 780)
        val poly = boxToPolygon(box)

        val (rx, ry) = mapper.ocrPointToRawFrame(120f, 340f)
        assertEquals(120f, rx, 1e-4f)
        assertEquals(340f, ry, 1e-4f)
        assertEquals(box, mapper.ocrBoxToRawFrame(box))
        assertEquals(poly, mapper.ocrPolygonToRawFrame(poly))

        val (sx, sy) = mapper.rawFramePointToScreen(120f, 340f)
        assertEquals(120f, sx, 1e-4f)
        assertEquals(340f, sy, 1e-4f)
        assertEquals(box, mapper.rawFrameBoxToScreen(box))
        assertEquals(poly, mapper.rawFramePolygonToScreen(poly))
        assertEquals(box, mapper.ocrBoxToScreen(box))

        val origin = Point2i(0, 0)
        val (lx, ly) = mapper.screenPointToOverlayLocal(120f, 340f, origin)
        assertEquals(120f, lx, 1e-4f)
        assertEquals(340f, ly, 1e-4f)
        assertEquals(box, mapper.screenBoxToOverlayLocal(box, origin))
    }

    @Test
    fun testCropAndScaleInverseMapping() {
        // 原帧 1080x2400，先裁掉 (100, 200) 起点的区域，再缩放 (scaleX=0.5, scaleY=0.25) 送入 OCR。
        val meta = FrameCaptureMetadata(
            frameId = 2L,
            timestampMs = 2_000L,
            captureWidth = 1080,
            captureHeight = 2400,
            contentBoundsInFrame = PixelBox(0, 0, 1080, 2400),
            ocrInputWidth = 440,
            ocrInputHeight = 500,
            cropLeft = 100,
            cropTop = 200,
            scaleX = 0.5f,
            scaleY = 0.25f,
            rotationDegrees = 0,
            screenWidth = 1080,
            screenHeight = 2400
        )
        val mapper = FrameCoordinateMapper(meta)

        val (rx, ry) = mapper.ocrPointToRawFrame(20f, 20f)
        assertEquals(140f, rx, 1e-4f)
        assertEquals(280f, ry, 1e-4f)

        val ocrBox = PixelBox(20, 20, 120, 120)
        val expectedRaw = PixelBox(140, 280, 340, 680)
        assertEquals(expectedRaw, mapper.ocrBoxToRawFrame(ocrBox))
        assertEquals(boxToPolygon(expectedRaw), mapper.ocrPolygonToRawFrame(boxToPolygon(ocrBox)))
    }

    @Test
    fun testRotationInverseMapping_0_90_180_270Degrees() {
        // 未旋转的裁剪缩放图尺寸为 400x200，其中目标框为 PixelBox(100, 50, 180, 90)。
        val expectedRaw = PixelBox(100, 50, 180, 90)

        // 0°
        val mapper0 = FrameCoordinateMapper(
            FrameCaptureMetadata(
                frameId = 3L,
                timestampMs = 3_000L,
                captureWidth = 400,
                captureHeight = 200,
                contentBoundsInFrame = PixelBox(0, 0, 400, 200),
                ocrInputWidth = 400,
                ocrInputHeight = 200,
                rotationDegrees = 0
            )
        )
        assertEquals(expectedRaw, mapper0.ocrBoxToRawFrame(PixelBox(100, 50, 180, 90)))

        // 90° CW: (u, v) -> (200 - v, u), OCR 尺寸 200x400, box -> [110..150, 100..180]
        val mapper90 = FrameCoordinateMapper(
            FrameCaptureMetadata(
                frameId = 4L,
                timestampMs = 4_000L,
                captureWidth = 400,
                captureHeight = 200,
                contentBoundsInFrame = PixelBox(0, 0, 400, 200),
                ocrInputWidth = 200,
                ocrInputHeight = 400,
                rotationDegrees = 90
            )
        )
        val (p90x, p90y) = mapper90.ocrPointToRawFrame(150f, 100f)
        assertEquals(100f, p90x, 1e-4f)
        assertEquals(50f, p90y, 1e-4f)
        assertEquals(expectedRaw, mapper90.ocrBoxToRawFrame(PixelBox(110, 100, 150, 180)))

        // 180° CW: (u, v) -> (400 - u, 200 - v), OCR 尺寸 400x200, box -> [220..300, 110..150]
        val mapper180 = FrameCoordinateMapper(
            FrameCaptureMetadata(
                frameId = 5L,
                timestampMs = 5_000L,
                captureWidth = 400,
                captureHeight = 200,
                contentBoundsInFrame = PixelBox(0, 0, 400, 200),
                ocrInputWidth = 400,
                ocrInputHeight = 200,
                rotationDegrees = 180
            )
        )
        val (p180x, p180y) = mapper180.ocrPointToRawFrame(300f, 150f)
        assertEquals(100f, p180x, 1e-4f)
        assertEquals(50f, p180y, 1e-4f)
        assertEquals(expectedRaw, mapper180.ocrBoxToRawFrame(PixelBox(220, 110, 300, 150)))

        // 270° CW: (u, v) -> (v, 400 - u), OCR 尺寸 200x400, box -> [50..90, 220..300]
        val mapper270 = FrameCoordinateMapper(
            FrameCaptureMetadata(
                frameId = 6L,
                timestampMs = 6_000L,
                captureWidth = 400,
                captureHeight = 200,
                contentBoundsInFrame = PixelBox(0, 0, 400, 200),
                ocrInputWidth = 200,
                ocrInputHeight = 400,
                rotationDegrees = 270
            )
        )
        val (p270x, p270y) = mapper270.ocrPointToRawFrame(50f, 300f)
        assertEquals(100f, p270x, 1e-4f)
        assertEquals(50f, p270y, 1e-4f)
        assertEquals(expectedRaw, mapper270.ocrBoxToRawFrame(PixelBox(50, 220, 90, 300)))

        // 组合：裁剪 (60, 40) + 缩放 0.5 + 90° 顺时针旋转
        // 原帧框 [260..420, 140..220] -> 裁剪后 [200..360, 100..180] -> 缩放后 [100..180, 50..90] -> 旋转 90° 后 [110..150, 100..180]
        val mapperCombined = FrameCoordinateMapper(
            FrameCaptureMetadata(
                frameId = 7L,
                timestampMs = 7_000L,
                captureWidth = 1000,
                captureHeight = 600,
                contentBoundsInFrame = PixelBox(0, 0, 1000, 600),
                ocrInputWidth = 200,
                ocrInputHeight = 400,
                cropLeft = 60,
                cropTop = 40,
                scaleX = 0.5f,
                scaleY = 0.5f,
                rotationDegrees = 90
            )
        )
        assertEquals(PixelBox(260, 140, 420, 220), mapperCombined.ocrBoxToRawFrame(PixelBox(110, 100, 150, 180)))
    }

    @Test
    fun testLetterboxAndNonOneToOneScreenScaling_withoutHardcodedStatusBarOffset() {
        // MediaProjection 捕获 540x1200，上下各 100px 留黑（有效区 540x1000），物理屏幕 1080x2000（2x 缩放）。
        val letterboxMeta = FrameCaptureMetadata(
            frameId = 8L,
            timestampMs = 8_000L,
            captureWidth = 540,
            captureHeight = 1200,
            contentBoundsInFrame = PixelBox(0, 100, 540, 1100),
            ocrInputWidth = 270,
            ocrInputHeight = 500,
            cropLeft = 0,
            cropTop = 100,
            scaleX = 0.5f,
            scaleY = 0.5f,
            rotationDegrees = 0,
            screenWidth = 1080,
            screenHeight = 2000,
            safeScreenBounds = PixelBox(0, 96, 1080, 1900)
        )
        val mapper = FrameCoordinateMapper(letterboxMeta)

        // 有效区左上角严格映射到物理屏幕 (0, 0)，绝不额外扣除 safeScreenBounds.top (96)。
        val (originX, originY) = mapper.rawFramePointToScreen(0f, 100f)
        assertEquals(0f, originX, 1e-4f)
        assertEquals(0f, originY, 1e-4f)

        val (endX, endY) = mapper.rawFramePointToScreen(540f, 1100f)
        assertEquals(1080f, endX, 1e-4f)
        assertEquals(2000f, endY, 1e-4f)

        val rawBox = PixelBox(50, 200, 250, 400)
        val expectedScreen = PixelBox(100, 200, 500, 600)
        assertEquals(expectedScreen, mapper.rawFrameBoxToScreen(rawBox))
        assertEquals(boxToPolygon(expectedScreen), mapper.rawFramePolygonToScreen(boxToPolygon(rawBox)))

        // OCR 框 [25..125, 50..150] -> raw [50..250, 200..400] -> screen [100..500, 200..600]
        assertEquals(expectedScreen, mapper.ocrBoxToScreen(PixelBox(25, 50, 125, 150)))

        // 左右留黑（pillarbox）+ 2x 屏幕缩放
        val pillarboxMeta = FrameCaptureMetadata(
            frameId = 9L,
            timestampMs = 9_000L,
            captureWidth = 1200,
            captureHeight = 500,
            contentBoundsInFrame = PixelBox(100, 0, 1100, 500),
            screenWidth = 2000,
            screenHeight = 1000
        )
        val pillarMapper = FrameCoordinateMapper(pillarboxMeta)
        assertEquals(PixelBox(200, 100, 600, 300), pillarMapper.rawFrameBoxToScreen(PixelBox(200, 50, 400, 150)))
    }

    @Test
    fun testOverlayLocalTransform_withNonZeroWindowOrigin() {
        val meta = FrameCaptureMetadata(
            frameId = 10L,
            timestampMs = 10_000L,
            captureWidth = 1080,
            captureHeight = 2400,
            contentBoundsInFrame = PixelBox(0, 0, 1080, 2400),
            screenWidth = 1080,
            screenHeight = 2400
        )
        val mapper = FrameCoordinateMapper(meta)
        val windowOrigin = Point2i(24, 88)

        val (lx, ly) = mapper.screenPointToOverlayLocal(124f, 288f, windowOrigin)
        assertEquals(100f, lx, 1e-4f)
        assertEquals(200f, ly, 1e-4f)

        val localBox = mapper.screenBoxToOverlayLocal(PixelBox(124, 288, 524, 688), windowOrigin)
        assertEquals(PixelBox(100, 200, 500, 600), localBox)
    }

    @Test
    fun testDetectContentBounds_detectsLetterboxAndPillarbox() {
        val black = 0xFF000000.toInt()
        val nearBlack = 0xFF030303.toInt()
        val white = 0xFFF5F5F5.toInt()

        // 上下各 60px 纯黑留黑（400x600）
        val letterbox = FrameCoordinateMapper.detectContentBounds(400, 600) { _, y ->
            if (y < 60 || y >= 540) black else white
        }
        assertEquals(PixelBox(0, 60, 400, 540), letterbox)

        // 奇数高度引起的 1px 非对称留黑（上 60px，下 61px）
        val oddLetterbox = FrameCoordinateMapper.detectContentBounds(400, 600) { _, y ->
            if (y < 60 || y >= 539) black else white
        }
        assertEquals(PixelBox(0, 60, 400, 539), oddLetterbox)

        // 左右各 80px 近纯黑留黑（600x400）
        val pillarbox = FrameCoordinateMapper.detectContentBounds(600, 400) { x, _ ->
            if (x < 80 || x >= 520) nearBlack else white
        }
        assertEquals(PixelBox(80, 0, 520, 400), pillarbox)
    }

    @Test
    fun testDetectContentBounds_doesNotMisCropDarkMangaOrSystemBars() {
        val pureBlack = 0xFF000000.toInt()
        val darkMangaBg = 0xFF141418.toInt()
        val whiteBubble = 0xFFFFFFFF.toInt()

        // 1. 暗色调（深灰）漫画整页：RGB=(20,20,24) 不属于纯黑留黑，绝不误裁
        val darkGrayPage = FrameCoordinateMapper.detectContentBounds(400, 600) { x, y ->
            if (x in 120..280 && y in 200..400) whiteBubble else darkMangaBg
        }
        assertEquals(PixelBox(0, 0, 400, 600), darkGrayPage)

        // 2. 四边纯黑的回忆/暗夜漫画页（中间一个白底气泡）：四边全黑不是 MediaProjection 留黑，绝不误裁
        val fourSideBlackManga = FrameCoordinateMapper.detectContentBounds(400, 600) { x, y ->
            if (x in 80..320 && y in 80..520) whiteBubble else pureBlack
        }
        assertEquals(PixelBox(0, 0, 400, 600), fourSideBlackManga)

        // 3. 仅顶部存在单边纯黑条（如黑色状态栏或顶部暗格分镜）：单边黑边不能误当留黑拉伸
        val topBarOnly = FrameCoordinateMapper.detectContentBounds(400, 600) { _, y ->
            if (y < 60) pureBlack else whiteBubble
        }
        assertEquals(PixelBox(0, 0, 400, 600), topBarOnly)

        // 4. 全黑加载页：绝不裁成空框或错误小框
        val allBlack = FrameCoordinateMapper.detectContentBounds(400, 600) { _, _ -> pureBlack }
        assertEquals(PixelBox(0, 0, 400, 600), allBlack)
    }
}

package dev.wildware.agents.app

import dev.wildware.agents.app.feed.CameraPhoto
import kotlin.test.Test
import kotlin.test.assertEquals

/** The sizes a taken photo is sent at: capped on its long side, never enlarged, shape kept. */
class CameraPhotoTest {
    @Test
    fun aPhotoWithinTheLimitKeepsItsSize() {
        assertEquals(3000 to 4000, CameraPhoto.fit(3000, 4000))
        assertEquals(4096 to 2304, CameraPhoto.fit(4096, 2304))
    }

    @Test
    fun aBigPhotoShrinksSoItsLongSideIsTheLimitAndItsShapeStays() {
        assertEquals(3072 to 4096, CameraPhoto.fit(6000, 8000))
        assertEquals(4096 to 3072, CameraPhoto.fit(8000, 6000))
        assertEquals(4096 to 4096, CameraPhoto.fit(9000, 9000))
    }

    @Test
    fun aVeryThinPhotoNeverShrinksToNothing() {
        assertEquals(4096 to 1, CameraPhoto.fit(40960, 2))
    }

    @Test
    fun decodingSkipsOnlyAsMuchAsLeavesTheLimit() {
        assertEquals(1, CameraPhoto.sampleSize(4000, 3000))
        assertEquals(1, CameraPhoto.sampleSize(8000, 6000))
        assertEquals(2, CameraPhoto.sampleSize(8192, 6000))
        assertEquals(4, CameraPhoto.sampleSize(16384, 12000))
    }
}

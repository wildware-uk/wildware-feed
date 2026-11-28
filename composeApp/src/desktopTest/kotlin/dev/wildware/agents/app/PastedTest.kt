package dev.wildware.agents.app

import dev.wildware.agents.app.feed.Pasted
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PastedTest {
    @Test
    fun `a picture copied as PNG and JPEG goes up as the PNG`() {
        val (kind, type) = Pasted.keptImage(listOf("public.jpeg", "public.png"))!!
        assertEquals("public.png", kind)
        assertEquals("image/png", type.mimeType)
    }

    @Test
    fun `a GIF from a web page stays a GIF`() {
        assertEquals("image/gif", Pasted.keptImage(listOf("com.compuserve.gif", "public.url"))!!.second.mimeType)
    }

    @Test
    fun `a HEIC photo has nothing kept and is turned into a JPEG`() {
        val types = listOf("public.heic")
        assertNull(Pasted.keptImage(types))
        assertEquals("public.heic", Pasted.convertedImage(types))
    }

    @Test
    fun `text on its own is no picture`() {
        val types = listOf("public.utf8-plain-text", "public.url")
        assertNull(Pasted.keptImage(types))
        assertNull(Pasted.convertedImage(types))
    }

    @Test
    fun `pasted pictures are named in order`() {
        assertEquals("pasted-image.png", Pasted.imageName(0, Pasted.Png))
        assertEquals("pasted-image-2.jpg", Pasted.imageName(1, Pasted.Jpeg))
    }

    @Test
    fun `an Android item is a file only when it has a readable address and no text`() {
        assertTrue(Pasted.takesItem(hasText = false, scheme = "content"))
        assertFalse(Pasted.takesItem(hasText = true, scheme = "content"))
        assertFalse(Pasted.takesItem(hasText = false, scheme = "https"))
        assertFalse(Pasted.takesItem(hasText = true, scheme = null))
        assertFalse(Pasted.takesItem(hasText = false, scheme = null))
    }
}

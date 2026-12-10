package dev.wildware.agents

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DocMediaRefsTest {
    @Test
    fun refs_are_found_outside_code_and_web_pictures_are_left_alone() {
        val text = "![The board](media:img1)\n[Report](media:f2 \"title\")\n`![no](media:code1)`\n```\n[no](media:fence1)\n```\n![Logo](https://example.com/logo.png)"
        assertEquals(
            listOf(DocMediaRefs.Ref("img1", "The board", embed = true), DocMediaRefs.Ref("f2", "Report", embed = false)),
            DocMediaRefs.parse(text),
        )
        assertTrue(DocMediaRefs.mayHold(text))
        assertFalse(DocMediaRefs.mayHold("![Logo](https://example.com/logo.png)"))
    }

    @Test
    fun a_doc_splits_into_its_text_and_each_ref_in_order() {
        val pieces = DocMediaRefs.split("Intro.\n\n![Pic](media:a1)\n\nMiddle ![Logo](https://example.com/l.png)\n[File](media:b2)")
        assertEquals(
            listOf(
                DocMediaRefs.Piece.Text("Intro.\n\n"),
                DocMediaRefs.Piece.Media(DocMediaRefs.Ref("a1", "Pic", embed = true)),
                DocMediaRefs.Piece.Text("\n\nMiddle ![Logo](https://example.com/l.png)\n"),
                DocMediaRefs.Piece.Media(DocMediaRefs.Ref("b2", "File", embed = false)),
            ),
            pieces,
        )
        // Text with no ref is one piece, as it was.
        assertEquals(listOf(DocMediaRefs.Piece.Text("Just ![x](https://e.com/x.png)")), DocMediaRefs.split("Just ![x](https://e.com/x.png)"))
    }

    @Test
    fun a_new_upload_gets_a_picture_ref_or_a_file_chip_by_its_kind() {
        assertEquals("![shot.png](media:m1)", DocMediaRefs.markdownFor("m1", "shot.png", "image"))
        assertEquals("![clip.mp4](media:m2)", DocMediaRefs.markdownFor("m2", "clip.mp4", "video"))
        assertEquals("![note.m4a](media:m3)", DocMediaRefs.markdownFor("m3", "note.m4a", "audio"))
        assertEquals("[a b.pdf](media:m4)", DocMediaRefs.markdownFor("m4", "a [b].pdf", "file"))
    }
}

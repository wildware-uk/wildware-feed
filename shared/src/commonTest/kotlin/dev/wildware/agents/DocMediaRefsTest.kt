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
                DocMediaRefs.Piece.Text("\nMiddle ![Logo](https://example.com/l.png)\n"),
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

    private fun text(markdown: String) = DocMediaRefs.Piece.Text(markdown)
    private fun media(id: String, text: String, embed: Boolean = true) = DocMediaRefs.Piece.Media(DocMediaRefs.Ref(id, text, embed))

    @Test
    fun a_ref_in_a_list_item_leaves_the_list_whole_and_is_a_link() {
        assertEquals(
            listOf(text("- one\n- [Pic](wildware-media:a1)\n- three\n\n"), media("b2", "Big")),
            DocMediaRefs.split("- one\n- ![Pic](media:a1)\n- three\n\n![Big](media:b2)\n"),
        )
        // A ref line right under an item belongs to the item.
        assertEquals(listOf(text("1. item\n[F](wildware-media:f1)")), DocMediaRefs.split("1. item\n[F](media:f1)"))
        assertEquals(listOf(text("> quoted\n> [P](wildware-media:a1)")), DocMediaRefs.split("> quoted\n> ![P](media:a1)"))
    }

    @Test
    fun a_ref_in_a_table_row_leaves_the_table_whole() {
        val table = "| a | b |\n|---|---|\n| ![P](media:a1) | x |\n| [F](media:f1) | y |"
        assertEquals(listOf(text("| a | b |\n|---|---|\n| [P](wildware-media:a1) | x |\n| [F](wildware-media:f1) | y |")), DocMediaRefs.split(table))
    }

    @Test
    fun a_ref_mid_sentence_leaves_the_paragraph_whole() {
        assertEquals(listOf(text("See [P](wildware-media:a1) here and `![x](media:c1)`.")), DocMediaRefs.split("See ![P](media:a1) here and `![x](media:c1)`."))
        // An empty caption still gives the link words to click.
        assertEquals(listOf(text("See [media](wildware-media:a1).")), DocMediaRefs.split("See ![](media:a1)."))
        assertEquals(listOf(text("See [shot.png](wildware-media:a1).")), DocMediaRefs.split("See ![](media:a1).") { "shot.png" })
    }

    @Test
    fun a_reference_link_still_finds_its_address_when_the_doc_is_cut() {
        val pieces = DocMediaRefs.split("Read [the guide][g].\n\n![P](media:a1)\n\nMore [here][g].\n\n[g]: https://example.com/guide")
        assertEquals(media("a1", "P"), pieces[1])
        assertEquals(3, pieces.size)
        for (piece in listOf(pieces[0], pieces[2])) {
            assertTrue((piece as DocMediaRefs.Piece.Text).markdown.contains("[g]: https://example.com/guide"), piece.toString())
        }
    }

    @Test
    fun refs_to_gone_media_are_taken_out_and_code_is_left_alone() {
        val doc = "Top\n![P](media:a1)\nSee [F](media:b2) and [K](media:c3).\n`[F](media:b2)`"
        assertEquals("Top\nSee  and [K](media:c3).\n`[F](media:b2)`", DocMediaRefs.without(doc, setOf("a1", "b2")))
        assertEquals(doc, DocMediaRefs.without(doc, emptySet()))
        assertEquals("a\n", DocMediaRefs.without("a\n![P](media:a1)", setOf("a1")))
    }

    @Test
    fun a_refused_save_and_a_drawn_link_name_their_media() {
        assertEquals("01ABC", DocMediaRefs.refusedId("no such media: 01ABC. Upload it first (create_upload)"))
        assertEquals(null, DocMediaRefs.refusedId("no such channel"))
        assertEquals("a1", DocMediaRefs.linkedId("wildware-media:a1"))
        assertEquals(null, DocMediaRefs.linkedId("https://example.com"))
    }
}

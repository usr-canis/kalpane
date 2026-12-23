package dev.kalpane.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NoteStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun store() = NoteStore(tmp.newFolder("notes"))

    @Test fun newNotebookHasOnePage() {
        val s = store()
        val book = s.createNotebook("Work")
        assertEquals(listOf("Page 1"), s.pageNames(book))
        assertEquals(1, s.notebooks().single().pages)
    }

    @Test fun pagesKeepOrderAndMove() {
        val s = store()
        val book = s.createNotebook("A")
        s.createPage(book); s.createPage(book)
        assertEquals(listOf("Page 1", "Page 2", "Page 3"), s.pageNames(book))
        s.movePage(PageRef(book, "Page 3"), -1)
        assertEquals(listOf("Page 1", "Page 3", "Page 2"), s.pageNames(book))
    }

    @Test fun textAndCanvasRoundTrip() {
        val s = store()
        val ref = PageRef(s.createNotebook("A"), "Page 1")
        val items = listOf(
            Stroke(id = "s", points = listOf(1f, 2f, 0.5f, 3f, 4f, 0.5f)),
            Shape(id = "r", kind = ShapeKind.Rectangle, x = 1f, y = 2f, w = 3f, h = 4f, rotation = 0.5f),
            Picture(id = "p", asset = "a".repeat(64) + ".png", x = 0f, y = 0f, w = 10f, h = 10f),
        )
        s.write(ref, PageData("# Hi", CanvasDoc(style = PageStyle("JetBrainsMono", 20f, Paper.Ruled), items = items)))
        val back = s.read(ref)
        assertEquals("# Hi", back.text)
        assertEquals(items, back.canvas.items)
        assertEquals(Paper.Ruled, back.canvas.style.paper)
        assertEquals("# Hi", s.textFile(ref).readText())
    }

    @Test fun renameMovesBothFilesAndKeepsOrder() {
        val s = store()
        val book = s.createNotebook("A")
        s.createPage(book)
        val ref = PageRef(book, "Page 1")
        s.write(ref, PageData("x", CanvasDoc(items = listOf(Stroke(points = listOf(0f, 0f, 1f))))))
        val renamed = s.renamePage(ref, "Ideas")
        assertEquals(listOf("Ideas", "Page 2"), s.pageNames(book))
        assertTrue(s.canvasFile(renamed).exists())
        assertFalse(s.canvasFile(ref).exists())
    }

    @Test fun deletePageRemovesFiles() {
        val s = store()
        val ref = PageRef(s.createNotebook("A"), "Page 1")
        s.deletePage(ref)
        assertTrue(s.pageNames("A").isEmpty())
    }

    @Test fun trashAndRestorePage() {
        val s = store()
        val trash = Trash(tmp.newFolder("trash"))
        val book = s.createNotebook("A")
        s.createPage(book)
        val ref = PageRef(book, "Page 1")
        s.write(ref, PageData("hello", CanvasDoc()))
        trash.trashPage(s, ref)
        assertEquals(listOf("Page 2"), s.pageNames(book))
        val entry = trash.list().single()
        assertEquals("Page 1", trash.restore(s, entry.id))
        assertEquals(listOf("Page 2", "Page 1"), s.pageNames(book))
        assertEquals("hello", s.read(ref).text)
        assertTrue(trash.list().isEmpty())
    }

    @Test fun trashNotebookRestoresUnderFreeName() {
        val s = store()
        val trash = Trash(tmp.newFolder("trash"))
        s.createNotebook("A")
        trash.trashNotebook(s, "A")
        s.createNotebook("A")
        assertEquals("A 2", trash.restore(s, trash.list().single().id))
    }

    @Test fun purgeRemovesOldItems() {
        val s = store()
        val trash = Trash(tmp.newFolder("trash"))
        val book = s.createNotebook("A")
        trash.trashPage(s, PageRef(book, "Page 1"), now = 0L)
        trash.purge(days = 30, now = 31L * 24 * 60 * 60 * 1000)
        assertTrue(trash.list().isEmpty())
    }

    @Test fun searchFindsTextAndRecentOrders() {
        val s = store()
        val book = s.createNotebook("A")
        s.write(PageRef(book, "Page 1"), PageData("# Plan\nShip the **release** today", CanvasDoc()))
        val hit = s.search("RELEASE").single()
        assertEquals("release", hit.snippet.substring(hit.start, hit.start + hit.length))
        assertTrue(s.search("missing").isEmpty())
        assertEquals(PageRef(book, "Page 1"), s.recent(1).single().ref)
    }

    @Test fun linksBacklinksAndTags() {
        val s = store()
        val a = s.createNotebook("A")
        val b = s.createNotebook("B")
        val target = s.createNamedPage(b, "Plan")
        s.write(PageRef(a, "Page 1"), PageData("Go to [[B/Plan]] #todo", CanvasDoc()))
        s.write(target, PageData("#todo #idea", CanvasDoc()))
        assertEquals(target, s.resolveLink(a, "B/Plan"))
        assertEquals(target, s.resolveLink(a, "plan"))
        assertEquals(listOf(PageRef(a, "Page 1")), s.backlinks(target))
        assertEquals(mapOf("#todo" to 2, "#idea" to 1), s.tags())
        assertEquals(1, s.search("#idea").size)
    }

    @Test fun longKannadaNamesStillLeaveRoomForEveryFile() {
        val s = store()
        val ref = s.renamePage(PageRef(s.createNotebook("A"), "Page 1"), "ಕಲ್ಪನೆ".repeat(30))
        assertTrue("${ref.name} (conflict 99).canvas.damaged-1700000000000.json".toByteArray().size <= 255)
        // Saving a drawing writes a temp file whose name is longer still.
        s.write(ref, PageData("x", CanvasDoc(items = listOf(Stroke(points = listOf(0f, 0f, 1f))))))
        assertEquals(1, s.read(ref).canvas.items.size)
        assertFalse(safeName("a".repeat(79) + "😀").last().isHighSurrogate())
    }

    @Test fun damagedDrawingIsReportedAndSurvivesTheNextSave() {
        val s = store()
        val ref = PageRef(s.createNotebook("A"), "Page 1")
        s.canvasFile(ref).writeText("{ broken")
        s.pages("A") // listing the notebook must not hide the problem from the editor
        val kept = s.open(ref).damaged!!
        s.write(ref, PageData("new", CanvasDoc()))
        assertEquals("{ broken", s.canvasFile(ref).resolveSibling(kept).readText())
    }

    @Test fun keptCopyCanBeRestoredBesideTheReplacement() {
        val s = store()
        val trash = Trash(tmp.newFolder("trash"))
        val ref = PageRef(s.createNotebook("A"), "Page 1")
        s.write(ref, PageData("mine", CanvasDoc()))
        trash.keepCopy(s, ref)
        s.write(ref, PageData("older", CanvasDoc()))
        val name = trash.restore(s, trash.list().single().id)
        assertEquals("mine", s.read(PageRef("A", name)).text)
        assertEquals("older", s.read(ref).text)
    }

    @Test fun restoredPageGetsItsImagesBackFromATrashedNotebook() {
        val s = store()
        val trash = Trash(tmp.newFolder("trash"))
        val ref = PageRef(s.createNotebook("A"), "Page 1")
        s.createPage("A")
        val asset = s.importAsset("A", byteArrayOf(1, 2, 3), "png")
        s.write(ref, PageData("", CanvasDoc(items = listOf(Picture(asset = asset, x = 0f, y = 0f, w = 1f, h = 1f)))))
        val page = trash.trashPage(s, ref)
        trash.trashNotebook(s, "A")
        trash.restore(s, page.id)
        assertTrue(s.assetFile("A", asset).exists())
    }

    @Test fun templateImagesAreCopiedWithThePage() {
        val s = store()
        s.createNotebook("A"); s.createNotebook("B")
        val asset = s.importAsset("A", byteArrayOf(1, 2, 3), "png")
        s.copyAssets("A", "B", PageData("", CanvasDoc(items = listOf(Picture(asset = asset, x = 0f, y = 0f, w = 1f, h = 1f)))))
        assertTrue(s.assetFile("B", asset).exists())
    }
}

/** A pull can change a page's files while it is open in the editor. */
class OpenPagesTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun page(text: String) = PageData(text, CanvasDoc())

    private fun setUp(): Triple<NoteStore, OpenPages, PageRef> {
        val s = NoteStore(tmp.newFolder("notes"))
        val ref = PageRef(s.createNotebook("A"), "Page 1")
        s.write(ref, page("start"))
        return Triple(s, OpenPages(s).also { it.open(ref) }, ref)
    }

    @Test fun savesNormally() {
        val (s, open, ref) = setUp()
        assertEquals(SaveResult.Saved, open.save(ref, page("one")))
        assertEquals(SaveResult.Saved, open.save(ref, page("two")))
        assertEquals("two", s.read(ref).text)
    }

    @Test fun pulledVersionReplacesAnUneditedPage() {
        val (s, open, ref) = setUp()
        s.textFile(ref).writeText("from GitHub")
        assertEquals("from GitHub", (open.save(ref, page("start")) as SaveResult.Reload).data.text)
        assertEquals("from GitHub", s.read(ref).text)
        assertEquals(SaveResult.Saved, open.save(ref, page("from GitHub"))) // the editor has caught up
        assertEquals(SaveResult.Saved, open.save(ref, page("next")))
        assertEquals("next", s.read(ref).text)
    }

    @Test fun editsAndPulledVersionAreBothKept() {
        val (s, open, ref) = setUp()
        s.textFile(ref).writeText("from GitHub")
        val copy = (open.save(ref, page("mine")) as SaveResult.Conflict).copy
        assertEquals("mine", s.read(ref).text)
        assertEquals("from GitHub", s.read(copy).text)
        assertEquals(listOf("Page 1", "Page 1 (conflict)"), s.pageNames("A"))
    }

    @Test fun deletedPageStaysDeletedUnlessEdited() {
        val (s, open, ref) = setUp()
        s.deletePage(ref)
        assertEquals(SaveResult.Gone, open.save(ref, page("start")))
        assertFalse(s.textFile(ref).exists())
        assertEquals(SaveResult.Saved, open.save(ref, page("still writing")))
        assertEquals("still writing", s.read(ref).text)
    }

    @Test fun lateSaveAfterRenameDoesNotBringTheOldPageBack() {
        val (s, open, ref) = setUp()
        s.renamePage(ref, "Ideas")
        open.forget(ref)
        assertEquals(SaveResult.Ignored, open.save(ref, page("late")))
        assertEquals(listOf("Ideas"), s.pageNames("A"))
    }
}

import hammer.ActionDriver
import hammer.FakeHammerHost
import hammer.OperationException
import hammer.host
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class EncyclopediaImportTest {
	private class Image(val id: Int, val name: String, val extension: String, val bytes: ByteArray)

	private class Entry(
		val id: Int,
		val name: String,
		val type: String,
		val text: String = "",
		val tags: List<String> = emptyList(),
		val aliases: List<String> = emptyList(),
		val images: MutableList<Int> = mutableListOf(),
	)

	private class Project {
		val entries = mutableListOf<Entry>()
		val images = mutableMapOf<Int, Image>()
		private var nextId = 100

		fun id() = nextId++
	}

	private val projects = mutableMapOf<String, Project>()
	private val imageReads = mutableListOf<Int>()
	private val refuse = mutableSetOf<String>()
	private val permitted = Regex("\"([a-z.]+)\"").findAll(java.io.File("manifest.toml").readText().substringAfter("operations = [").substringBefore("]"))
		.map { it.groupValues[1] }.toSet()
	private val offered = mutableListOf("image.bytes", "image.add.bytes")
	private val refuseExtensions = mutableSetOf<String>()

	private fun project(name: String) = projects.getOrPut(name) { Project() }

	init {
		val first = project("Book One")
		first.images[1] = Image(1, "alice", "png", byteArrayOf(1))
		first.images[2] = Image(2, "alice-older", "jpg", byteArrayOf(2))
		first.images[3] = Image(3, "map", "png", byteArrayOf(3))
		first.entries += Entry(1, "Alice", "person", "Curious. ![me](hammer://image/2)", listOf("main"), listOf("Al"), mutableListOf(1, 2))
		first.entries += Entry(2, "Wonderland", "place", "Down the hole. ![map](<hammer://image/3>) ![gone](hammer://image/9)", images = mutableListOf(3))
		first.entries += Entry(3, "White Rabbit", "person", "Late.", listOf("main"))
		first.entries += Entry(4, "Cheshire Cat", "person", "Grins.", images = mutableListOf(3, 8))
		first.entries += Entry(5, "Machine", "gadget")
		val second = project("Book Two")
		second.entries += Entry(1, "white rabbit", "person", "Still late.")
		project("Notes")
		host = FakeHammerHost(
			mapOf(
				"project.list" to { _ -> obj { put("projects", JsonArray(projects.keys.map { name -> obj { put("name", name); put("projectId", "") } })) } },
				"entry.list" to ::entryList,
				"entry.read" to ::entryRead,
				"entry.create" to ::entryCreate,
				"image.list" to ::imageList,
				"entry.images.add" to ::imagesAdd,
				"ops.list" to { _ -> obj { put("operations", JsonArray(offered.map(::operation))) } },
			).mapValues { (name, answer) -> { input: JsonObject -> permit(name); answer(input) } },
			bytesOutput = mapOf("image.bytes" to { input -> permit("image.bytes"); imageBytes(input) }),
			bytesInput = mapOf("image.add.bytes" to { input, bytes -> permit("image.add.bytes"); imageAdd(input, bytes) }),
		)
	}

	/** Refuses an operation the manifest does not ask for, as Hammer does and the fake host does not. */
	private fun permit(name: String) {
		if (name !in permitted) throw OperationException("Forbidden", "The manifest does not ask for $name")
	}

	private fun obj(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject(block)

	private fun JsonObject.str(key: String) = this[key]!!.jsonPrimitive.content

	private fun JsonObject.num(key: String) = this[key]!!.jsonPrimitive.int

	private fun JsonObject.strings(key: String) = (this[key] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()

	private fun projectOf(input: JsonObject) = projects[input.str("project")] ?: throw OperationException("NotFound", "No project")

	private fun entryOf(input: JsonObject) = projectOf(input).entries.find { it.id == input.num("id") } ?: throw OperationException("NotFound", "No entry")

	private fun entryList(input: JsonObject): JsonElement {
		val type = input["type"]?.jsonPrimitive?.content
		val tag = input["tag"]?.jsonPrimitive?.content
		val entries = projectOf(input).entries.filter { (type == null || it.type == type) && (tag == null || tag in it.tags) }
		return obj {
			put("entries", JsonArray(entries.map { e -> obj { put("id", e.id); put("name", e.name); put("type", e.type) } }))
		}
	}

	private fun entryJson(e: Entry) = obj {
		put("id", e.id)
		put("name", e.name)
		put("type", e.type)
		put("text", e.text)
		put("tags", JsonArray(e.tags.map(::JsonPrimitive)))
		put("aliases", JsonArray(e.aliases.map(::JsonPrimitive)))
		put("images", JsonArray(e.images.map(::JsonPrimitive)))
	}

	private fun entryRead(input: JsonObject) = entryJson(entryOf(input))

	private fun entryCreate(input: JsonObject): JsonElement {
		val project = projectOf(input)
		if (input.str("name") in refuse) throw OperationException("InvalidInput", "No room")
		val entry = Entry(project.id(), input.str("name"), input.str("type"), input.str("text"), input.strings("tags"), input.strings("aliases"))
		project.entries += entry
		return entryJson(entry)
	}

	private fun operation(name: String) = obj {
		put("name", name)
		put("description", "")
		put("access", "read")
		put("scope", "content")
		put("input", obj {})
		put("output", obj {})
	}

	private fun imageJson(image: Image) = obj {
		put("id", image.id)
		put("name", image.name)
		put("extension", image.extension)
		put("inUse", true)
	}

	private fun imageList(input: JsonObject): JsonElement = obj { put("images", JsonArray(projectOf(input).images.values.map(::imageJson))) }

	private fun imageBytes(input: JsonObject): ByteArray {
		imageReads += input.num("id")
		return projectOf(input).images[input.num("id")]?.bytes ?: throw OperationException("NotFound", "No image")
	}

	private fun imageAdd(input: JsonObject, bytes: ByteArray): JsonElement {
		if (input.str("extension") in refuseExtensions) throw OperationException("InvalidInput", "Not a ${input.str("extension")}")
		val project = projectOf(input)
		val image = Image(project.id(), input.str("name"), input.str("extension"), bytes)
		project.images[image.id] = image
		return imageJson(image)
	}

	private fun imagesAdd(input: JsonObject): JsonElement {
		val project = projectOf(input)
		val entry = entryOf(input)
		entry.images += input.num("imageId")
		return obj {
			put("images", JsonArray(entry.images.map { id -> project.images.getValue(id).let { i -> obj { put("id", i.id); put("name", i.name); put("extension", i.extension) } } }))
		}
	}

	@AfterTest
	fun resetBatches() {
		batchEntries = BATCH_ENTRIES
		batchBytes = BATCH_BYTES
	}

	private fun driver(project: String = "Book Two") = ActionDriver("copy", ::importEncyclopedia, project)

	private val ActionDriver.markdown get() = page!!.markdown!!

	@Test
	fun `the first page offers every other project`() {
		val driver = driver().open()
		val from = driver.page!!.fields.first { it.key == "from" }
		assertEquals(listOf("Book One", "Notes"), from.options!!.map { it.value })
		assertEquals(JsonPrimitive("Book One"), driver.values["from"])
		assertEquals(JsonPrimitive("all"), driver.values["type"])
	}

	@Test
	fun `with no other project it says so and ends`() {
		projects.keys.retainAll(setOf("Book Two"))
		val driver = driver().open()
		assertTrue(driver.ended)
		assertEquals(listOf("There is no other project to copy from"), driver.messages)
	}

	@Test
	fun `the preview lists what it will copy and what is here already`() {
		val driver = driver().open().press("preview")
		assertTrue("3 entries to copy from **Book One**:\n\nAlice, Wonderland, Cheshire Cat" in driver.markdown, driver.markdown)
		assertTrue("1 entry has the same name and type as one here, and will be skipped:\n\nWhite Rabbit" in driver.markdown, driver.markdown)
		assertTrue("1 entry is of a type" in driver.markdown, driver.markdown)
		assertEquals(listOf("back", "copy"), driver.page!!.buttons.map { it.id })
		assertEquals("Copy 3 entries", driver.page!!.buttons.last().label)
		assertEquals(1, project("Book Two").entries.size)
	}

	@Test
	fun `type and tag narrow what is copied`() {
		val driver = driver().open().fill("type", "person").fill("tag", "#main").press("preview")
		assertTrue("1 entry to copy from **Book One**:\n\nAlice" in driver.markdown, driver.markdown)
		assertEquals("Copy 1 entry", driver.page!!.buttons.last().label)
	}

	@Test
	fun `nothing to copy has only Back, which keeps the picks`() {
		val driver = driver().open().fill("from", "Notes").fill("type", "place").press("preview")
		assertEquals("There is nothing in **Notes** to copy that matches.", driver.markdown)
		assertEquals(listOf("back"), driver.page!!.buttons.map { it.id })
		driver.press("back")
		assertEquals(JsonPrimitive("Notes"), driver.values["from"])
		assertEquals(JsonPrimitive("place"), driver.values["type"])
	}

	@Test
	fun `copying brings text, tags, aliases, and images, each image once`() {
		val driver = driver().open().press("preview").press("copy")
		val book = project("Book Two")
		assertEquals(listOf("white rabbit", "Alice", "Wonderland", "Cheshire Cat"), book.entries.map { it.name })

		val alice = book.entries.first { it.name == "Alice" }
		assertEquals(listOf("main"), alice.tags)
		assertEquals(listOf("Al"), alice.aliases)
		// Image 2 is in the text and the entry's images: added once, for the text.
		val older = book.images.values.first { it.name == "alice-older" }
		assertEquals("Curious. ![me](hammer://image/${older.id})", alice.text)
		assertEquals(listOf("alice", "alice-older"), alice.images.map { book.images.getValue(it).name })
		assertEquals(byteArrayOf(1).toList(), book.images.getValue(alice.images.first()).bytes.toList())

		// A missing image leaves the text and the entry's images.
		val land = book.entries.first { it.name == "Wonderland" }
		val map = book.images.values.first { it.name == "map" }
		assertEquals("Down the hole. ![map](<hammer://image/${map.id}>) ", land.text)
		assertEquals(listOf(map.id), land.images)

		val cat = book.entries.first { it.name == "Cheshire Cat" }
		assertEquals(listOf(map.id), cat.images)
		assertEquals(3, book.images.size)

		assertTrue(driver.ended.not())
		val report = driver.markdown
		assertTrue(report.startsWith("Copied 3 entries from **Book One**, with 3 images."), report)
		assertTrue("- **Wonderland**: 1 image could not be copied" in report, report)
		assertTrue("- **Cheshire Cat**: 1 image could not be copied" in report, report)
	}

	@Test
	fun `running it again copies nothing twice`() {
		driver().open().press("preview").press("copy")
		val again = driver().open().press("preview")
		assertTrue(again.markdown.startsWith("There is nothing in **Book One** to copy."), again.markdown)
		assertEquals(4, project("Book Two").entries.size)
	}

	@Test
	fun `an entry added after the preview but before Copy is skipped`() {
		val driver = driver().open().press("preview")
		project("Book Two").entries += Entry(50, "ALICE", "person")
		driver.press("copy")
		assertEquals(1, project("Book Two").entries.count { it.name.equals("alice", ignoreCase = true) })
		assertTrue(driver.markdown.startsWith("Copied 2 entries"), driver.markdown)
	}

	@Test
	fun `a failed entry is reported and the rest still copy`() {
		refuse += "Wonderland"
		val driver = driver().open().press("preview").press("copy")
		assertEquals(listOf("white rabbit", "Alice", "Cheshire Cat"), project("Book Two").entries.map { it.name })
		assertTrue(driver.markdown.startsWith("Copied 2 entries"), driver.markdown)
		assertTrue("- **Wonderland**: No room" in driver.markdown, driver.markdown)
	}

	@Test
	fun `progress is reported per entry`() {
		driver().open().press("preview").press("copy")
		val progress = (host as FakeHammerHost).progress
		assertEquals(listOf("Copying Alice", "Copying Wonderland", "Copying Cheshire Cat"), progress.mapNotNull { it["message"]?.jsonPrimitive?.content })
	}

	@Test
	fun `an entry here of another type does not block one of the same name`() {
		project("Book Two").entries += Entry(60, "Wonderland", "thing")
		val driver = driver().open().press("preview")
		assertTrue(driver.markdown.startsWith("3 entries to copy"), driver.markdown)
	}

	@Test
	fun `a name repeated in the source is copied once`() {
		project("Book One").entries += Entry(6, "ALICE", "person", "A stray copy.")
		val driver = driver().open().press("preview")
		assertTrue("1 entry has the same name and type as another in **Book One**, and only the first is copied:\n\nALICE" in driver.markdown, driver.markdown)
		driver.press("copy")
		assertEquals(1, project("Book Two").entries.count { it.name.equals("alice", ignoreCase = true) })
	}

	@Test
	fun `links and titled images are rewritten, and a missing one leaves nothing behind`() {
		val first = project("Book One")
		first.entries.clear()
		first.entries += Entry(10, "Atlas", "thing", "[see](hammer://image/3) ![m](hammer://image/3 \"Map\") [gone](hammer://image/9) ![](<hammer://image/9> \"x\")")
		driver().open().press("preview").press("copy")
		val map = project("Book Two").images.values.single()
		assertEquals("[see](hammer://image/${map.id}) ![m](hammer://image/${map.id} \"Map\") [gone]() ", project("Book Two").entries.last().text)
	}

	@Test
	fun `an image that cannot be added still leaves the entry and its other images`() {
		refuseExtensions += "jpg"
		val driver = driver().open().press("preview").press("copy")
		val book = project("Book Two")
		val alice = book.entries.first { it.name == "Alice" }
		assertEquals(listOf("alice"), alice.images.map { book.images.getValue(it).name })
		assertEquals("Curious. ", alice.text)
		assertTrue(driver.markdown.startsWith("Copied 3 entries"), driver.markdown)
		assertTrue("- **Alice**: 1 image could not be copied (Not a jpg)" in driver.markdown, driver.markdown)
	}

	@Test
	fun `a large copy goes a batch at a time, and an image shared across batches is copied once`() {
		batchEntries = 2
		val driver = driver().open().press("preview").press("copy")
		assertTrue(driver.markdown.startsWith("Copied 2 of 3 entries from **Book One** so far."), driver.markdown)
		assertEquals(listOf("stop", "continue"), driver.page!!.buttons.map { it.id })
		driver.press("continue")
		assertTrue(driver.markdown.startsWith("Copied 3 entries from **Book One**, with 3 images."), driver.markdown)
		val book = project("Book Two")
		val map = book.images.values.single { it.name == "map" }
		assertEquals(listOf(map.id), book.entries.first { it.name == "Cheshire Cat" }.images)
	}

	@Test
	fun `a batch also ends once enough image bytes are read`() {
		batchBytes = 2
		val driver = driver().open().press("preview").press("copy")
		assertTrue(driver.markdown.startsWith("Copied 1 of 3 entries"), driver.markdown)
	}

	@Test
	fun `Stop ends with a report of what is left`() {
		batchEntries = 1
		val driver = driver().open().press("preview").press("copy").press("stop")
		assertTrue(driver.markdown.startsWith("Copied 1 entry from **Book One**, with 2 images. Stopped with 2 entries left to copy."), driver.markdown)
		assertEquals(2, project("Book Two").entries.size)
	}

	@Test
	fun `references follow Hammer's rules, sizes included`() {
		val first = project("Book One")
		first.entries.clear()
		first.entries += Entry(10, "Atlas", "thing", "![w](hammer://image/3?w=50) ![gone](hammer://image/9?w=20) x.hammer://image/3 hammer://image/3x [l](hammer://image/9?w=1)")
		driver().open().press("preview").press("copy")
		val map = project("Book Two").images.values.single()
		assertEquals("![w](hammer://image/${map.id}?w=50)  x.hammer://image/3 hammer://image/3x [l]()", project("Book Two").entries.last().text)
	}

	@Test
	fun `a Hammer without the raw-byte operations is told so before anything is copied`() {
		val started = driver().open().press("preview")
		for (missing in offered.toList()) {
			offered -= missing
			val driver = driver().open()
			assertTrue(driver.ended)
			assertEquals(listOf("Encyclopedia Import needs Hammer 4.1 or later"), driver.messages)
			offered += missing
		}
		// A run kept from before goes no further either.
		offered.clear()
		started.press("copy")
		assertEquals(listOf("Encyclopedia Import needs Hammer 4.1 or later"), started.messages)
		assertEquals(1, project("Book Two").entries.size)
	}

	@Test
	fun `an image's bytes are copied as they are, zeros included`() {
		project("Book One").images[1] = Image(1, "content", "png", byteArrayOf(0, -1, 0, 9))
		driver().open().fill("type", "person").press("preview").press("copy")
		val book = project("Book Two")
		val alice = book.entries.first { it.name == "Alice" }
		assertEquals(byteArrayOf(0, -1, 0, 9).toList(), book.images.getValue(alice.images.first()).bytes.toList())
		assertEquals("content", book.images.getValue(alice.images.first()).name)
	}

	@Test
	fun `an image is fetched once in a run, and one that is gone never`() {
		batchEntries = 1
		// Image 9 is gone: Wonderland names it in its text, and the Cat, a batch later, shows it.
		project("Book One").entries.first { it.name == "Cheshire Cat" }.images += 9
		val driver = driver().open().press("preview").press("copy").press("continue").press("continue")
		assertTrue(driver.markdown.startsWith("Copied 3 entries"), driver.markdown)
		assertEquals(0, imageReads.count { it == 9 })
		assertEquals(1, imageReads.count { it == 3 })
	}

	@Test
	fun `a missing image goes whole, with brackets in its alt text or parentheses in its title`() {
		val first = project("Book One")
		first.entries.clear()
		first.entries += Entry(
			10,
			"Atlas",
			"thing",
			"a ![see [b](c)](hammer://image/9) b ![map](hammer://image/9 \"A (old) map\") c ![x \\] y](hammer://image/9 'q') d ![kept](hammer://image/3 \"A (new) map\") e",
		)
		driver().open().press("preview").press("copy")
		val map = project("Book Two").images.values.single()
		assertEquals("a  b  c  d ![kept](hammer://image/${map.id} \"A (new) map\") e", project("Book Two").entries.last().text)
	}
}

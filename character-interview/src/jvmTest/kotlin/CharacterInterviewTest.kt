import hammer.ActionDriver
import hammer.ActionReply
import hammer.ActionRequest
import hammer.EntityRef
import hammer.FakeHammerHost
import hammer.OperationException
import hammer.TextFormat
import hammer.host
import hammer.stateOf
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.Json
import hammer.ops.Entry

class CharacterInterviewTest {
	private val created = mutableListOf<JsonObject>()
	private val updated = mutableListOf<JsonObject>()

	/** The project's entries by id, which entry.read and entry.update work on. */
	private val entries = mutableMapOf(
		4 to Entry(id = 4, name = "Tomas", text = "A smuggler.", tags = listOf("crew"), aliases = listOf("Tom")),
		5 to Entry(id = 5, name = "Ines"),
	)

	init {
		host = FakeHammerHost(mapOf("entry.create" to ::createEntry, "entry.read" to ::readEntry, "entry.update" to ::updateEntry))
	}

	private fun entry(input: JsonObject) =
		entries[input["id"]!!.jsonPrimitive.int] ?: throw OperationException("NotFound", "No such entry")

	private fun readEntry(input: JsonObject): JsonElement = Json.encodeToJsonElement(entry(input))

	private fun updateEntry(input: JsonObject): JsonElement {
		val entry = entry(input)
		if (input["project"]!!.jsonPrimitive.content == "Locked") throw OperationException("PermissionDenied", "Not allowed")
		updated += input
		return Json.encodeToJsonElement(entry.copy(text = input["text"]!!.jsonPrimitive.content).also { entries[it.id] = it })
	}

	private fun createEntry(input: JsonObject): JsonElement {
		if (input["project"]!!.jsonPrimitive.content == "Locked") throw OperationException("PermissionDenied", "Not allowed")
		created += input
		return Json.encodeToJsonElement(Entry(id = 12, name = input["name"]!!.jsonPrimitive.content))
	}

	private fun driver(project: String = "Storm") = ActionDriver("interview", ::interview, project)

	/** The interview started for Mara with the quick set, on its first page of questions. */
	private fun mara(project: String = "Storm") = driver(project).open().fill("name", "Mara").run()

	/** An interview for an existing entry, on the first page, which picks it. */
	private fun existing(project: String = "Storm") = driver(project).open().fill("to", "existing")

	/** The first page's input as Hammer before 4.1 sends it, with no call when the destination changes. */
	private fun unswapped(to: String, name: String = "") = buildJsonObject {
		put("to", to)
		put("name", name)
		put("set", "quick")
	}

	/** The quick interview started for the entry [id], on its first page of questions. */
	private fun interviewing(id: Int, project: String = "Storm") = existing(project).fill("entry", EntityRef("entry", id)).run()

	/** Goes from the first page of the quick interview's questions to its review. */
	private fun ActionDriver.review() = press("next").press("next").press("next").press("next")

	private val ActionDriver.title get() = page!!.title
	private val ActionDriver.markdown get() = page!!.markdown

	private fun ActionDriver.value(key: String) = values.getValue(key).jsonPrimitive.content

	private fun ActionReply.Field.initial() = default?.jsonPrimitive?.content

	@Test
	fun `each set has its pages and questions, numbered through the set`() {
		val sizes = SETS.keys.associateWith { questionSet(it).let { set -> set.pages.size to set.questions.size } }
		assertEquals(mapOf("quick" to (4 to 12), "full" to (8 to 33), "proust" to (5 to 31)), sizes)
		val quick = questionSet("quick")
		assertEquals(listOf("Who they are", "Wants and fears", "Wounds and secrets", "Voice"), quick.pages.map { it.heading })
		assertEquals("Picture them sitting across from you. Answer as they would, or in your own words about them.", quick.pages[0].intro)
		assertNull(quick.pages[1].intro)
		assertEquals((1..12).toList(), quick.questions.map { it.number })
		assertEquals("What's your motto, spoken or not?", quick.questions.last().text)
	}

	@Test
	fun `the first page asks where the answers go, who for, and which interview, and back shows it again`() {
		val driver = driver().open()
		fun fields() = driver.page!!.fields.map { field -> listOf(field.key, field.label, field.required, field.onChange, field.options.map { it.value to it.label }) }
		val manifest = fields()
		assertTrue(driver.requests.isEmpty())
		assertEquals(listOf("to", "name", "set"), manifest.map { it.first() })
		assertEquals(listOf("new", "existing"), driver.page!!.fields[0].options.map { it.value })
		assertEquals(
			listOf("quick" to "Quick (12 questions)", "full" to "Full (33 questions)", "proust" to "Proust questionnaire (31 questions)"),
			driver.page!!.fields[2].options.map { it.value to it.label },
		)
		assertEquals(listOf("new", "", "quick"), listOf("to", "name", "set").map { driver.value(it) })

		driver.fill("name", "Mara").run().press("back")
		assertEquals(manifest, fields())
		assertEquals(listOf("new", "Mara", "quick"), listOf("to", "name", "set").map { driver.value(it) })
		assertEquals(listOf("next"), driver.page!!.buttons.map { it.id })
	}

	@Test
	fun `changing where the answers go swaps the name for a picker of people, keeping both and the interview`() {
		val driver = driver().open().fill("name", "bad~name").fill("set", "full").fill("to", "existing")
		assertEquals(listOf("to", "entry", "set"), driver.page!!.fields.map { it.key })
		assertEquals(listOf("existing", "full"), listOf("to", "set").map { driver.value(it) })
		// Hammer's own Run stays on the page.
		assertTrue(driver.page!!.buttons.isEmpty())
		val picker = driver.page!!.fields[1]
		assertEquals("entity", picker.type)
		assertEquals(listOf("entry"), picker.kinds)
		assertEquals(listOf("person"), picker.entryTypes)
		assertFalse(picker.multiple)

		driver.fill("entry", EntityRef("entry", 4)).fill("to", "new")
		assertEquals(listOf("new", "bad~name", "full"), listOf("to", "name", "set").map { driver.value(it) })
		driver.fill("to", "existing").run()
		assertEquals("Tomas: The basics (1 of 8)", driver.title)
	}

	@Test
	fun `without a change call, the page after the first has the name or the picker it lacked`() {
		val first = interview(ActionRequest("interview", "Storm", input = unswapped("existing", "Mara")))
		val picking = first.page!!
		assertEquals(listOf("entry", "set"), picking.fields.map { it.key })
		assertTrue(picking.fields[0].required)
		assertEquals(listOf("back" to false, "next" to true), picking.buttons.map { it.id to it.validate })
		val pick = buildJsonObject {
			putJsonObject("entry") { put("kind", "entry"); put("id", 4) }
			put("set", "quick")
		}
		val questions = next(picking.state, pick).page!!
		assertEquals("Tomas: Who they are (1 of 4)", questions.title)

		// Back on the first page, which now has the picker, changing to a new entry leads to the name.
		val back = interview(ActionRequest("interview", "Storm", button = "back", state = questions.state)).page!!
		assertEquals(listOf("to", "entry", "set"), back.fields.map { it.key })
		val naming = next(back.state, JsonObject(pick + ("to" to JsonPrimitive("new")))).page!!
		assertEquals(listOf("name" to "Mara", "set" to "quick"), naming.fields.map { it.key to it.initial() })
		assertEquals("Mara: Who they are (1 of 4)", next(naming.state, unswapped("new", "Mara")).page!!.title)
	}

	@Test
	fun `a run kept on the first page of version 1_0_0 goes on to the character`() {
		val state = Json.parseToJsonElement("""{"name":"Mara","set":"full","step":0}""")
		val page = next(state, buildJsonObject { put("to", "new") }).page!!
		assertEquals(listOf("name" to "Mara", "set" to "full"), page.fields.map { it.key to it.initial() })
	}

	@Test
	fun `a set is read whatever its spacing, leaving out what is not a page of questions`() {
		val set = parseQuestionSet(
			"# Title\nBefore any page.\n\n##  First  \r\nAn intro  \nover two lines.\n\n\nAnd a second.\n\n" +
				"-   One?  \n- Two,\n  continued?\n\n\n## Only an intro\nNo questions.\n## Second\n-\n- Three?",
		)
		assertEquals(listOf("First", "Second"), set.pages.map { it.heading })
		assertEquals("An intro\nover two lines.\n\nAnd a second.", set.pages[0].intro)
		assertNull(set.pages[1].intro)
		assertEquals(listOf(1 to "One?", 2 to "Two, continued?", 3 to "Three?"), set.questions.map { it.number to it.text })
		assertTrue(parseQuestionSet("Nothing here\n- Nor here?").pages.isEmpty())
	}

	@Test
	fun `a set that is missing or has no questions fails`() {
		val resources = createTempDirectory().toFile()
		File(resources, "sets").mkdirs()
		File(resources, "sets/empty.md").writeText("## Nothing\nNo questions here.\n")
		host = FakeHammerHost(resourceDirectory = resources)
		assertEquals("The interview empty has no questions", assertFailsWith<IllegalStateException> { questionSet("empty") }.message)
		assertEquals("There is no interview named gone", assertFailsWith<IllegalStateException> { questionSet("gone") }.message)
		resources.deleteRecursively()
	}

	@Test
	fun `each page of questions is titled with the name and where it is, and the last leads to the review`() {
		val driver = mara()
		assertEquals("""{"name":"Mara","set":"quick","step":2}""", driver.page!!.state.toString())

		val first = driver.page!!
		assertEquals("Picture them sitting across from you. Answer as they would, or in your own words about them.", first.markdown)
		assertEquals(listOf("q1", "q2", "q3"), first.fields.map { it.key })
		assertEquals("What do people call you, and what do you wish they called you?", first.fields[0].label)
		assertTrue(first.fields.all { it.type == "text" && it.format == TextFormat.Plain && it.multiline && !it.required })
		assertEquals(listOf(Triple("back", "Back", false), Triple("next", "Next", true)), first.buttons.map { Triple(it.id, it.label, it.validate) })
		assertTrue(first.buttons.single { it.id == "next" }.primary)

		val titles = (1..4).map { driver.title.also { driver.press("next") } }
		assertEquals(
			listOf("Mara: Who they are (1 of 4)", "Mara: Wants and fears (2 of 4)", "Mara: Wounds and secrets (3 of 4)", "Mara: Voice (4 of 4)"),
			titles,
		)
		assertEquals("Mara: Review", driver.title)
		assertEquals(listOf("back", "write"), driver.page!!.buttons.map { it.id })
		assertEquals("Create entry", driver.page!!.buttons.single { it.primary }.label)
		assertTrue(driver.page!!.fields.isEmpty())

		driver.press("back")
		assertEquals("Mara: Voice (4 of 4)", driver.title)
		assertNull(driver.markdown)
		assertEquals(listOf("q10", "q11", "q12"), driver.page!!.fields.map { it.key })
		assertEquals("Review", driver.page!!.buttons.single { it.id == "next" }.label)
	}

	@Test
	fun `back keeps what was typed, back to the name and forward again`() {
		val driver = mara().fill("q1", "Mara, or *Captain*").press("next").fill("q4", "The sea").press("back")
		assertEquals("Mara, or *Captain*", driver.value("q1"))
		assertEquals("", driver.value("q2"))

		driver.press("back")
		val first = driver.page!!
		assertNull(first.title)
		assertEquals(listOf("to" to "new", "name" to "Mara", "set" to "quick"), first.fields.map { it.key to it.initial() })
		assertEquals(listOf("next"), first.buttons.map { it.id })
		assertEquals(0, driver.state<Interview>()!!.step)

		driver.fill("name", "Mara Vell").press("next")
		assertEquals("Mara Vell: Who they are (1 of 4)", driver.title)
		assertEquals("Mara, or *Captain*", driver.value("q1"))
		driver.press("next")
		assertEquals("The sea", driver.value("q4"))
	}

	@Test
	fun `switching sets keeps each set's answers`() {
		val driver = mara().fill("q1", "Mara").press("back").fill("set", "full").press("next")
		assertEquals("Mara: The basics (1 of 8)", driver.title)
		assertEquals("", driver.value("q1"))
		driver.fill("q1", "Mara Vell, Mars to her crew").press("back").fill("set", "quick").press("next")
		assertEquals("Mara", driver.value("q1"))
		assertEquals(mapOf("quick/1" to "Mara", "full/1" to "Mara Vell, Mars to her crew"), driver.state<Interview>()!!.answers)
		driver.press("back").fill("set", "proust").press("next")
		assertEquals("Mara: Character (1 of 5)", driver.title)
		assertEquals("Questions from the confession album Marcel Proust filled in around 1890, put to your character.", driver.markdown)
	}

	private val review = """
		## Who they are

		**What do people call you, and what do you wish they called you?**

		Mara. *Captain*, one day.

		**What do you do with your days?**

		Mends nets.

		## Wounds and secrets

		**What happened to you that still hurts?**

		The storm took her brother.

		She never found him.
	""".trimIndent()

	/** Mara's interview with answers on the first and third pages, at its review. */
	private fun reviewed(project: String = "Storm") = mara(project)
		.fill("q1", "Mara. *Captain*, one day.\n").fill("q2", "  Mends nets.").press("next")
		.press("next")
		.fill("q7", "The storm took her brother.\n\nShe never found him.").press("next")
		.press("next")

	@Test
	fun `the review shows the entry as it will be written`() {
		val driver = reviewed()
		assertEquals("Mara: Review", driver.title)
		assertEquals(review, driver.markdown)
	}

	@Test
	fun `headings in an answer sit under its page's heading`() {
		val driver = mara()
			.fill("q1", "# Names\n\nMara.\n\n## At sea\n\n*Captain*.\n\n```\n# kept\n```\n\n#1 on deck")
			.fill("q2", "### Days\n\nNets.")
			.review()
		val expected = """
			## Who they are

			**What do people call you, and what do you wish they called you?**

			### Names

			Mara.

			#### At sea

			*Captain*.

			```
			# kept
			```

			#1 on deck

			**What do you do with your days?**

			### Days

			Nets.
		""".trimIndent()
		assertEquals(expected, driver.markdown)
	}

	/** The entry written for Mara with [answer] to the first question and "Nets." to the second. */
	private fun entryWith(answer: String) = mara().fill("q1", answer).fill("q2", "Nets.")
		.review()
		.markdown!!
		.removePrefix("## Who they are\n\n**What do people call you, and what do you wish they called you?**\n\n")
		.removeSuffix("\n\n**What do you do with your days?**\n\nNets.")

	@Test
	fun `an answer goes in line for line`() {
		val answer = "Mara.\nCaptain, one day.\n- not yet\n> she says\n1. first mate\n    the old way\n---\nNets *and* rope"
		assertEquals(answer, entryWith(answer))
	}

	@Test
	fun `a code fence an answer leaves open is closed before the next question`() {
		assertEquals("```\n# kept\n```", entryWith("```\n# kept"))
		assertEquals("Code:\n~~~~\n~~~\n# kept\n~~~~", entryWith("Code:\n~~~~\n~~~\n# kept"))
		assertEquals("```kotlin\nval x = 1\n```\n\nDone.", entryWith("```kotlin\nval x = 1\n```\n\nDone."))
		assertEquals("A ```span``` here", entryWith("A ```span``` here"))
	}

	/** Text whose code starts on a list item's or a quote's first line, and so ends with it: none is left open. */
	private val contained = listOf(
		"- ```\n  salt\n  ```",
		"1. ~~~\n   salt\n   ~~~",
		"- ```\n  salt\n\n  rope\n  ```\n\nAfter",
		"- ```\n  salt",
		"- ```\n  salt\nAfter",
		"> ```\n> salt",
		"> - ```\n>   salt\n>   ```",
	)

	@Test
	fun `code that ends with its list item or quote in an answer is left as it is`() {
		for (answer in contained) assertEquals(answer, entryWith(answer))
	}

	@Test(timeout = 5000)
	fun `code in deeply nested quotes is read quickly when a line leaves one of them`() {
		val answer = "> ".repeat(60) + "```\n" + "> ".repeat(59) + "salt"
		assertEquals(answer, entryWith(answer))
	}

	@Test
	fun `a fence an answer opens after a list item's code is closed`() {
		assertEquals("- ```\n  salt\n```\nrope\n```", entryWith("- ```\n  salt\n```\nrope"))
	}

	@Test
	fun `a heading after a list item's code sits under its page's, and one in the code is kept`() {
		assertEquals("- ```\n  # kept\n  ```\n### Later", entryWith("- ```\n  # kept\n  ```\n# Later"))
		assertEquals("- ```\n  # kept\n### Later", entryWith("- ```\n  # kept\n# Later"))
	}

	@Test
	fun `text over a line of equals signs is a heading under its page's`() {
		assertEquals("### Names\n\nMara.\n\n#### Later", entryWith("Names\n===\n\nMara.\n\n## Later"))
		assertEquals("### First\n### Second\nMara.", entryWith("First\nSecond\n=\nMara."))
		assertEquals("### Room \\#", entryWith("Room #\n==="))
		assertEquals("Mara.\n---", entryWith("Mara.\n---"))
		assertEquals("- nets\n===", entryWith("- nets\n==="))
		assertEquals("Mara.\n\n===", entryWith("Mara.\n\n==="))
		assertEquals("```\nMara.\n===\n```", entryWith("```\nMara.\n===\n```"))
	}

	@Test
	fun `create entry adds the person and opens them`() {
		val driver = reviewed().press("write")
		val input = created.single()
		assertEquals(listOf("Storm", "Mara", "person", review), listOf("project", "name", "type", "text").map { input[it]!!.jsonPrimitive.content })
		assertEquals("entry" to 12, driver.opened?.let { it.place to it.id })
		assertEquals(listOf("Added Mara to the encyclopedia"), driver.messages)
		assertTrue(driver.ended)
	}

	@Test
	fun `a refused entry says why and stays on the review`() {
		val driver = reviewed("Locked").press("write")
		assertEquals(mapOf("" to "Not allowed"), driver.errors)
		assertEquals("Mara: Review", driver.title)
		assertFalse(driver.ended)
		assertTrue(created.isEmpty() && driver.messages.isEmpty())
	}

	/** What [tomas] adds to the entry. */
	private val added = "## Who they are\n\n**What do you do with your days?**\n\nRuns salt."

	/** Tomas's interview with one answer, at its review. */
	private fun tomas(project: String = "Storm") = interviewing(4, project).fill("q2", "Runs salt.").review()

	@Test
	fun `interviewing an existing entry goes by its name, and adds the answers after its text`() {
		val driver = interviewing(4)
		assertEquals("Tomas: Who they are (1 of 4)", driver.title)
		driver.fill("q2", "Runs salt.").review()
		assertEquals("Tomas: Review", driver.title)
		assertTrue(driver.markdown!!.endsWith(added))
		assertFalse("A smuggler." in driver.markdown!!)
		assertEquals(listOf("back" to "Back", "write" to "Add to entry"), driver.page!!.buttons.map { it.id to it.label })
		assertTrue(updated.isEmpty())

		driver.press("write")
		// Only the text is sent, so Hammer leaves the name, tags, and aliases as they are.
		assertEquals(setOf("project", "id", "text"), updated.single().keys)
		assertEquals("Storm", updated.single()["project"]!!.jsonPrimitive.content)
		assertEquals("A smuggler.\n\n$added", entries.getValue(4).text)
		assertTrue(created.isEmpty())
		assertEquals("entry" to 4, driver.opened?.let { it.place to it.id })
		assertEquals(listOf("Added the interview to Tomas"), driver.messages)
		assertTrue(driver.ended)
	}

	@Test
	fun `the answers go after the entry's text as it is when they are added`() {
		val driver = tomas()
		entries[4] = entries.getValue(4).copy(text = "A smuggler, retired.")
		driver.press("write")
		assertTrue(entries.getValue(4).text.startsWith("A smuggler, retired.\n\n## Who they are\n"))
	}

	/** What comes before the interview once it is added to an entry with [text]. */
	private fun before(text: String): String {
		entries[4] = entries.getValue(4).copy(text = text)
		tomas().press("write")
		return entries.getValue(4).text.removeSuffix(added)
	}

	@Test
	fun `one blank line parts an entry's text from the interview`() {
		assertEquals("A smuggler.\n\n", before("A smuggler."))
		assertEquals("A smuggler.\n\n", before("A smuggler.\n"))
		assertEquals("A smuggler.\n\n", before("A smuggler.\n\n\n"))
		assertEquals("  A smuggler.\n\n", before("  A smuggler."))
		assertEquals("", before(""))
		assertEquals("", before(" \n"))
	}

	@Test
	fun `a code fence an entry leaves open is closed before the interview`() {
		assertEquals("Code:\n~~~~\n~~~\nsalt\n~~~~\n\n", before("Code:\n~~~~\n~~~\nsalt"))
		assertEquals("```\nsalt\n```\n\n", before("```\nsalt\n```"))
		// In a list item, a fence that is not indented would end the item and open another.
		assertEquals("- Cargo\n  ```\n  salt\n  ```\n\n", before("- Cargo\n  ```\n  salt"))
	}

	@Test
	fun `code that ends with its list item or quote in an entry is left as it is`() {
		for (text in contained) assertEquals("$text\n\n", before(text))
	}

	@Test
	fun `a fence on a line of its own under a list item runs past the item, as Hammer reads it`() {
		assertEquals("- Cargo\n  ```\n  salt\n\nAfter\n  ```\n\n", before("- Cargo\n  ```\n  salt\n\nAfter"))
	}

	@Test
	fun `an existing entry has to be picked`() {
		val state = existing().page!!.state
		for (input in listOf("""{"entry":null}""", """{"entry":{"kind":"scene","id":4}}""")) {
			val reply = next(state, Json.parseToJsonElement(input) as JsonObject)
			assertEquals(mapOf("entry" to "Pick a character"), reply.errors, input)
		}
	}

	@Test
	fun `a picked entry that cannot be read says why on the page it was picked on`() {
		val driver = interviewing(99)
		assertEquals(mapOf("entry" to "No such entry"), driver.errors)
		assertEquals(listOf("to", "entry", "set"), driver.page!!.fields.map { it.key })
		driver.fill("entry", EntityRef("entry", 4)).run()
		assertEquals("Tomas: Who they are (1 of 4)", driver.title)
	}

	@Test
	fun `an entry deleted before the answers are added, or one refused, keeps them on the review`() {
		val deleted = tomas()
		val entry = entries.remove(4)!!
		deleted.press("write")
		assertEquals(mapOf("" to "No such entry"), deleted.errors)
		assertEquals("Tomas: Review", deleted.title)

		entries[4] = entry
		val locked = tomas("Locked").press("write")
		assertEquals(mapOf("" to "Not allowed"), locked.errors)
		assertFalse(locked.ended)
		assertEquals("A smuggler.", entries.getValue(4).text)
	}

	@Test
	fun `with nothing answered there is nothing to add to an existing entry`() {
		val driver = interviewing(4).review()
		assertEquals("No question has an answer, so there is nothing to add to the entry.", driver.markdown)
		assertEquals(listOf("back"), driver.page!!.buttons.map { it.id })
		interview(ActionRequest("interview", "Storm", button = "write", state = driver.page!!.state))
		assertTrue(updated.isEmpty())
	}

	@Test
	fun `going back and changing where the answers go keeps the name, the pick, and the answers`() {
		val driver = mara().fill("q2", "Mends nets.").press("back")
		driver.fill("to", "existing").fill("entry", EntityRef("entry", 4)).press("next")
		assertEquals("Tomas: Who they are (1 of 4)", driver.title)
		assertEquals("Mends nets.", driver.value("q2"))

		driver.press("back").fill("entry", EntityRef("entry", 5)).fill("to", "new").fill("to", "existing")
		assertEquals("""{"kind":"entry","id":5}""", driver.values.getValue("entry").toString())
		driver.press("next")
		assertEquals("Ines: Who they are (1 of 4)", driver.title)

		driver.press("back").fill("to", "new")
		assertEquals("Mara", driver.value("name"))
		driver.press("next").review().press("write")
		assertEquals("Mara", created.single()["name"]!!.jsonPrimitive.content)
		assertTrue(updated.isEmpty())
	}

	@Test
	fun `a name Hammer would refuse is pointed out on the page it was typed on`() {
		val driver = driver().open().run()
		assertEquals(mapOf("name" to "Enter a name"), driver.errors)
		driver.fill("name", "bad~name").run()
		assertEquals(mapOf("name" to "A name cannot have ~"), driver.errors)
		assertEquals(listOf("to", "name", "set"), driver.page!!.fields.map { it.key })

		driver.fill("name", "  Mara  ").run().press("back").fill("name", "Mara.").press("next")
		assertEquals(mapOf("name" to "A name cannot end with a dot"), driver.errors)
		assertEquals(0, driver.state<Interview>()!!.step)
		driver.fill("name", "Mara").press("next")
		assertEquals("Mara: Who they are (1 of 4)", driver.title)

		assertNull(nameProblem("Zoë O'Neil-Ruiz (the elder), 2nd"))
		assertNull(nameProblem("李小龙"))
		assertNull(nameProblem("x".repeat(MAX_NAME)))
		assertEquals("A name is at most 64 characters", nameProblem("x".repeat(MAX_NAME + 1)))
		assertEquals("A name cannot have # ~", nameProblem("a#b~c#"))
		assertEquals("Enter a name", nameProblem(""))
	}

	@Test
	fun `letters past U+FFFF are taken in a name, and emoji are not`() {
		assertNull(nameProblem("\uD842\uDFB7野"))
		assertNull(nameProblem("\uD835\uDC00da"))
		assertEquals("A name cannot have \uD83D\uDE00", nameProblem("Mara \uD83D\uDE00\uD83D\uDE00"))
		assertEquals("A name cannot have \uD800", nameProblem("Mara\uD800"))
	}

	@Test
	fun `blank answers are left out`() {
		val driver = mara().fill("q1", " \n ").fill("q2", "Fishing").press("next")
		assertEquals(mapOf("quick/2" to "Fishing"), driver.state<Interview>()!!.answers)
		driver.press("back").fill("q2", "").press("next")
		assertEquals(emptyMap<String, String>(), driver.state<Interview>()!!.answers)
		driver.press("next").press("next").press("next")
		assertEquals("No question has an answer, so the entry for Mara will have no text.", driver.markdown)
		driver.press("write")
		assertEquals("", created.single()["text"]!!.jsonPrimitive.content)
	}

	@Test
	fun `a name with characters that would format it reads as it is on the review`() {
		val state = stateOf(Interview("*Mara* <Vell>", "quick", questionSet("quick").pages.size + 1))
		assertEquals("No question has an answer, so the entry for \\*Mara\\* \\<Vell\\> will have no text.", next(state).page!!.markdown)
	}

	private fun next(state: JsonElement?, input: JsonObject = JsonObject(emptyMap())) =
		interview(ActionRequest("interview", "Storm", input = input, button = "next", state = state))

	@Test
	fun `a state it cannot read starts again on the first page with what it can`() {
		for (state in listOf(null, JsonPrimitive("nonsense"), buildJsonObject { put("name", 3) })) {
			val reply = next(state)
			assertEquals(listOf("to" to "new", "name" to "", "set" to "quick"), reply.page!!.fields.map { it.key to it.initial() }, "$state")
			assertEquals("This interview could not carry on from where it was left, so it starts again here", reply.message)
		}

		val stale = next(buildJsonObject {
			put("name", "Mara")
			put("set", "custom")
			put("step", 2)
			putJsonObject("answers") {
				put("quick/1", "Kept")
				put("quick/2", 7)
			}
		})
		val character = next(stale.page!!.state, buildJsonObject { put("to", "new") })
		assertEquals(listOf("Mara", "quick"), character.page!!.fields.map { it.initial() })
		val restarted = next(character.page!!.state, buildJsonObject {
			put("name", "Mara")
			put("set", "quick")
		})
		assertEquals("Mara: Who they are (1 of 4)", restarted.page!!.title)
		assertEquals("Kept", restarted.page!!.fields[0].initial())

		val past = next(next(stateOf(Interview("Mara", "full", 42))).page!!.state, buildJsonObject { put("to", "new") })
		assertEquals(listOf("Mara", "full"), past.page!!.fields.map { it.initial() })
		assertTrue(created.isEmpty())
	}

	@Test
	fun `starting again keeps an entry that was picked`() {
		val state = interviewing(4).page!!.state as JsonObject
		val reply = next(JsonObject(state + ("step" to JsonPrimitive(42))))
		assertEquals(listOf("to", "entry", "set"), reply.page!!.fields.map { it.key })
		assertEquals("existing", reply.page!!.fields[0].initial())
		assertEquals("""{"kind":"entry","id":4}""", reply.page!!.fields[1].default.toString())
	}

	@Test
	fun `a resumed run carries on where it was left`() {
		val driver = mara().fill("q1", "Mara").press("next").fill("q4", "A boat").resume().press("next")
		assertTrue(driver.requests.last().resumed)
		assertEquals("Mara: Wounds and secrets (3 of 4)", driver.title)
		assertEquals(mapOf("quick/1" to "Mara", "quick/4" to "A boat"), driver.state<Interview>()!!.answers)
		assertTrue(driver.messages.isEmpty())
	}
}

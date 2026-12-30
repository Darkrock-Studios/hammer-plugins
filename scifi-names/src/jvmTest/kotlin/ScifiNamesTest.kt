import hammer.ActionDriver
import kotlinx.serialization.json.decodeFromJsonElement
import hammer.ActionReply
import hammer.ActionRequest
import hammer.FakeHammerHost
import hammer.OperationException
import hammer.host
import hammer.stateOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.Json
import hammer.ops.Entry

class ScifiNamesTest {
	private val created = mutableListOf<JsonObject>()

	init {
		host = FakeHammerHost(
			mapOf(
				"entry.create" to { input ->
					if (input["project"]!!.jsonPrimitive.content == "Locked") throw OperationException("PermissionDenied", "Not allowed")
					created += input
					Json.encodeToJsonElement(Entry(id = 1, name = input["name"]!!.jsonPrimitive.content))
				},
			),
		)
	}

	private fun driver(action: String, project: String = "Storm") = ActionDriver(action, ::names, project)

	/** Each action of the manifest with its styles. */
	private val styles = java.io.File("manifest.toml").readText().split("[[actions]]").drop(1).associate { action ->
		Regex("name = \"(\\w+)\"").find(action)!!.groupValues[1] to
			Regex("value = \"([\\w-]+)\"").findAll(action).map { it.groupValues[1] }.toList()
	}

	@Test
	fun `a seed gives the same names again`() {
		val names = generate(42, "characters", NamesInput("harsh"))
		assertEquals(names, generate(42, "characters", NamesInput("harsh")))
		assertNotEquals(names, generate(43, "characters", NamesInput("harsh")))
		assertEquals(8, names.size)
		assertEquals(MAX_NAMES, generate(1, "characters", NamesInput("harsh", 99)).size)
		assertFailsWith<IllegalStateException> { generate(42, "characters", NamesInput("atlantean")) }
		assertFailsWith<IllegalStateException> { generate(42, "characters", NamesInput("../things/naval")) }
		assertFailsWith<IllegalStateException> { generate(42, "robots", NamesInput("harsh")) }
	}

	@Test
	fun `every style of every action in the manifest gives names, no two alike`() {
		assertEquals(KINDS.keys, styles.keys)
		assertEquals(listOf(6, 3, 4), styles.values.map { it.size })
		for ((kind, list) in styles) for (style in list) for (seed in 1L..5) {
			val names = generate(seed, kind, NamesInput(style, 20))
			assertTrue(names.size == 20 && names.toSet().size == 20 && names.all { it[0].isUpperCase() && it.trim() == it }, "$kind $style: $names")
		}
	}

	@Test
	fun `an alien's names are made up, with a second unless asked not to`() {
		val real = lines("characters", "clipped", "names")!!
		val names = generate(3, "characters", NamesInput("clipped", 20))
		assertTrue(names.all { it.split(' ').let { parts -> parts.size == 2 && parts.none(real::contains) } }, "$names")
		assertTrue(names.all { '\'' in it })
		assertTrue(generate(3, "characters", NamesInput("clipped", 20, long = false)).none { ' ' in it || it in real })
	}

	@Test
	fun `a world's name sounds like a star's without being one, or follows a pattern`() {
		val real = lines("worlds", "stars", "names")!!
		assertTrue(real.size > 500 && "Aldebaran" in real && "Titan" in real)
		assertTrue((1L..10).flatMap { generate(it, "worlds", NamesInput("stars", 20)) }.none { ' ' in it || it in real })
		val settled = generate(4, "worlds", NamesInput("settled", 20))
		assertTrue(settled.all { name -> ' ' in name && name.split(' ').none { it.removeSuffix("'s") in real } }, "$settled")
		val catalogue = generate(4, "worlds", NamesInput("catalogue", 20))
		assertTrue(catalogue.all { it.matches(Regex("(\\p{Lu}\\p{Ll}+|[A-Z]{2,3})[- ][1-9]\\d+([b-g]|\\.\\d\\d)")) }, "$catalogue")
		assertTrue(catalogue.none { it.substringBefore('-').substringBefore(' ') in lines("worlds", "catalogue", "surveyors")!! })
	}

	@Test
	fun `a ship's name is made of the style's words, after a prefix unless asked not to`() {
		val prefixes = lines("things", "naval", "prefixes")!!
		val virtues = lines("things", "naval", "virtues")!!
		val names = generate(6, "things", NamesInput("naval", 20))
		assertTrue(names.all { it.substringBefore(' ') in prefixes })
		assertTrue(names.any { it.substringAfter(' ') in virtues })
		val bare = generate(6, "things", NamesInput("naval", 20, long = false))
		assertTrue(bare.none { it.substringBefore(' ') in prefixes } && bare.any { it in virtues })
		assertTrue(generate(6, "things", NamesInput("lyrical", 20, long = false)).any { " of " in it })
	}

	@Test
	fun `a handle, a designation, and a company each have a long form`() {
		fun names(kind: String, style: String, long: Boolean) = (1L..5).flatMap { generate(it, kind, NamesInput(style, 20, long)) }
		assertTrue(names("characters", "handles", false).all { it.matches(Regex("[A-Z][a-z]+(-?[a-z]+|_?\\d+)?")) })
		assertTrue(names("characters", "handles", true).all { it.matches(Regex("\\p{L}+ \"[^\" ]+\" \\p{L}+")) })
		val classes = lines("characters", "designations", "classes")!!
		assertTrue(names("characters", "designations", false).none { name -> classes.any(name::startsWith) })
		assertTrue(names("characters", "designations", true).all { name -> classes.any { name.startsWith("$it ") } })
		val roots = lines("things", "corporations", "roots")!!
		val suffixes = lines("things", "corporations", "suffixes")!!
		assertTrue(names("things", "corporations", false).none { it in roots || suffixes.any(it::endsWith) })
		assertTrue(names("things", "corporations", true).all { name -> suffixes.any { name.endsWith(" $it") } })
	}

	@Test
	fun `the page has a name to add for each, more names, and the options in its state`() {
		val driver = driver("worlds").open().fill("style", "settled").fill("count", 3).run()
		val state = driver.state<NamesState>()!!
		assertEquals(listOf("settled", 3), listOf(state.options.style, state.options.count))
		val names = generate(state.seed, "worlds", state.options)
		assertEquals("Press a name to add it to the encyclopedia as a place.\n\n${names.joinToString("\n") { "- $it" }}\n", driver.page!!.markdown)
		assertEquals(names.indices.map { "add:$it" } + "more", driver.page!!.buttons.map { it.id })
		assertEquals(names, driver.page!!.buttons.filter { it.inline }.map { it.label })
		assertEquals("More names", driver.page!!.buttons.single { !it.inline }.label)
	}

	@Test
	fun `pressing a name adds it as its kind of entry and marks it`() {
		for ((kind, type) in KINDS) {
			val driver = driver(kind).open().fill("count", 2).run()
			val names = driver.state<NamesState>()!!.let { generate(it.seed, kind, it.options) }
			driver.press("add:1")
			assertEquals(listOf("Added ${names[1]} to the encyclopedia"), driver.messages)
			assertEquals(listOf("Storm", type.name.lowercase(), names[1]), listOf("project", "type", "name").map { created.last()[it]!!.jsonPrimitive.content })
			assertTrue(driver.page!!.markdown!!.contains("- ${names[1]} (added)"))
			assertEquals(listOf("add:0", "more"), driver.page!!.buttons.map { it.id })
		}
	}

	@Test
	fun `more names are new ones of the same options, none added`() {
		val driver = driver("things").open().fill("style", "lyrical").fill("count", 4).fill("long", false).run().press("add:0")
		val before = driver.state<NamesState>()!!
		driver.press("more")
		val after = driver.state<NamesState>()!!
		assertNotEquals(before.seed, after.seed)
		assertEquals(listOf("lyrical", 4, false), listOf(after.options.style, after.options.count, after.options.long))
		assertEquals(0, after.added)
		assertEquals(5, driver.page!!.buttons.size)
	}

	@Test
	fun `a refused entry says why on the page and marks nothing`() {
		val driver = driver("things", "Locked").open().run()
		val page = driver.page
		driver.press("add:0")
		assertEquals(mapOf("" to "Not allowed"), driver.errors)
		assertTrue(driver.messages.isEmpty())
		assertSame(page, driver.page)
		assertTrue(created.isEmpty())
	}

	@Test
	fun `a page whose state is unreadable ends the action, and a name not in the list or an unknown action fails`() {
		val stale = names(ActionRequest("things", "Storm", button = "more", state = JsonPrimitive("add:42:0:0")))
		assertEquals("""{"message":"That list of names is out of date; run the action again"}""", stale.toJson())
		val state = stateOf(NamesState(42, NamesInput("naval", 2)))
		assertFailsWith<IllegalStateException> { names(ActionRequest("things", "Storm", button = "add:2", state = state)) }
		assertFailsWith<IllegalStateException> { names(ActionRequest("robots", "Storm", input = JsonObject(mapOf("style" to JsonPrimitive("naval"))))) }
		assertTrue(created.isEmpty())
	}

	/** What the manifest and a page say of a field, but for its default and whether changing it calls the action. */
	private fun described(fields: List<ActionReply.Field>) =
		fields.map { field -> listOf(field.key, field.type, field.label, field.options.map { it.value to it.label }, field.min, field.max) }

	@Test
	fun `the page has the manifest's fields, filled in with the options`() {
		for (kind in KINDS.keys) {
			val driver = driver(kind).open()
			val manifest = described(driver.page!!.fields)
			driver.fill("count", 3).run()
			assertEquals(manifest, described(driver.page!!.fields))
			assertEquals(driver.page!!.fields.filter { it.type != "int" }, driver.page!!.fields.filter { it.onChange })
			assertEquals("3", driver.values.getValue("count").jsonPrimitive.content)
		}
	}

	@Test
	fun `changing a choice or toggle makes a new list, and the count waits for more names`() {
		val driver = driver("things").open().fill("style", "lyrical").fill("count", 4).run().press("add:0")
		val before = driver.state<NamesState>()!!
		driver.fill("count", 2)
		assertEquals(before.seed, driver.state<NamesState>()!!.seed)
		driver.fill("style", "naval")
		val after = driver.state<NamesState>()!!
		assertEquals("style", driver.requests.last().changed)
		assertEquals(listOf("naval", 2, 0), listOf(after.options.style, after.options.count, after.added))
		driver.fill("long", false).fill("count", 3).press("more")
		assertEquals(listOf("naval", 3, false), driver.state<NamesState>()!!.options.let { listOf(it.style, it.count, it.long) })
		assertEquals(4, driver.page!!.buttons.size)
	}

	/** The page after pressing [button] on a list of two names, with [input] in its fields, as Hammer 4.0 sends it without a change call. */
	private fun pressed(button: String, vararg input: Pair<String, JsonPrimitive>) =
		names(ActionRequest("things", "Storm", input = JsonObject(mapOf(*input)), button = button, state = stateOf(NamesState(42, NamesInput("lyrical", count = 2))))).page!!

	private fun ActionReply.Page.options() = fields.associate { it.key to it.default!!.jsonPrimitive.content }

	private fun ActionReply.Page.names() = Json.decodeFromJsonElement<NamesState>(state!!)

	@Test
	fun `without a change call, more names takes the options, and adding a name keeps the list and them`() {
		val edited = arrayOf("style" to JsonPrimitive("naval"), "count" to JsonPrimitive(5))
		assertEquals(listOf("naval", 5), pressed("more", *edited).names().options.let { listOf(it.style, it.count) })
		val added = pressed("add:1", *edited)
		assertEquals(listOf(42L, "lyrical", 2, 2), added.names().let { listOf(it.seed, it.options.style, it.options.count, it.added) })
		assertEquals(generate(42, "things", NamesInput("lyrical", count = 2))[1], created.single()["name"]!!.jsonPrimitive.content)
		assertEquals(listOf("naval", "5"), listOf("style", "count").map { added.options()[it] })
	}

	@Test
	fun `a page without the fields, or with a count out of range, still makes names`() {
		assertEquals(listOf("lyrical", 2), pressed("more").names().options.let { listOf(it.style, it.count) })
		assertEquals(MAX_NAMES, pressed("more", "count" to JsonPrimitive(99_999_999_999)).names().options.count)
		assertEquals(2, pressed("more", "count" to JsonPrimitive("many")).names().options.count)
	}

	@Test
	fun `a count out of range stops more names, but not adding a name`() {
		val driver = driver("things").open().fill("count", 2).run()
		val state = driver.state<NamesState>()!!
		driver.fill("count", MAX_NAMES + 1).press("more")
		assertEquals(setOf("count"), driver.errors.keys)
		driver.press("add:1")
		assertTrue(driver.errors.isEmpty())
		assertEquals(generate(state.seed, "things", state.options)[1], created.single()["name"]!!.jsonPrimitive.content)
	}
}

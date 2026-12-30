import hammer.ActionDriver
import kotlinx.serialization.json.decodeFromJsonElement
import hammer.ActionReply
import hammer.ActionRequest
import hammer.FakeHammerHost
import hammer.OperationException
import hammer.host
import hammer.stateOf
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.Json
import hammer.ops.Entry

class RealNamesTest {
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

	private fun driver(project: String = "Storm") = ActionDriver("names", ::names, project)

	@Test
	fun `a seed gives the same names again, with surnames`() {
		val names = generate(42, NamesInput())
		assertEquals(names, generate(42, NamesInput()))
		assertNotEquals(names, generate(43, NamesInput()))
		assertEquals(8, names.size)
		assertTrue(names.all { ' ' in it })
		assertEquals(MAX_NAMES, generate(1, NamesInput(count = 99)).size)
	}

	@Test
	fun `given names come from the decade's list of the gender asked for`() {
		val list = nameList("american", "feminine-1880")!!
		val names = generate(7, NamesInput(era = "1880", gender = "feminine", count = 20, surnames = false))
		assertTrue(names.all { it in list })
		assertTrue("Mary" in list && "John" !in list)
		assertTrue("Mary" !in nameList("american", "masculine-1900")!!)
	}

	@Test
	fun `an era without lists of its own gives the nearest decade's names, or those of all years`() {
		fun women(era: String) = generate(42, NamesInput(culture = "mexican", era = era, gender = "feminine", surnames = false))
		assertNull(nameList("mexican", "feminine-1930"))
		assertEquals(women("1940"), women("1930"))
		assertEquals(women("any"), women("1890"))
		assertEquals(generate(42, NamesInput()), generate(42, NamesInput(era = "1700")))
		assertFailsWith<IllegalStateException> { generate(42, NamesInput(culture = "atlantean")) }
	}

	@Test
	fun `a culture's format orders the name`() {
		val surnames = nameList("japanese", "surnames")!!
		val given = nameList("japanese", "masculine-1950")!!
		val names = generate(3, NamesInput(culture = "japanese", era = "1950", gender = "masculine"))
		assertTrue(names.all { it.substringBefore(' ') in surnames && it.substringAfter(' ') in given })
		assertTrue(generate(3, NamesInput(culture = "japanese", gender = "masculine", surnames = false)).none { ' ' in it })
		assertTrue("François" in nameList("french", "surnames")!! && "Hélène" in nameList("french", "feminine-1950")!!)
	}

	@Test
	fun `every culture in the manifest gives names of each gender and rarity`() {
		val manifest = java.io.File("manifest.toml").readText()
		val cultures = Regex("value = \"(\\w+)\", label = \"[^\"]+\" }").findAll(manifest.substringBefore("key = \"era\"")).map { it.groupValues[1] }.toList()
		assertTrue(cultures.size > 20 && "american" in cultures)
		for (culture in cultures) for (gender in listOf("feminine", "masculine")) for (rarity in listOf("common", "typical", "rare")) {
			val names = generate(11, NamesInput(culture, "1950", gender, rarity, 5))
			assertTrue(names.size == 5 && names.all { ' ' in it }, "$culture $gender $rarity: $names")
		}
	}

	@Test
	fun `a culture may have two surnames, or a surname list for each gender`() {
		assertTrue(generate(5, NamesInput(culture = "mexican", count = 20)).all { it.count { c -> c == ' ' } >= 2 })

		assertNull(nameList("russian", "surnames"))
		val women = nameList("russian", "surnames-feminine")!!
		val men = nameList("russian", "surnames-masculine")!!
		assertTrue("Ivanova" in women && "Ivanov" !in women && "Ivanov" in men && "Ivanova" !in men)
		assertTrue(generate(5, NamesInput(culture = "russian", gender = "feminine", count = 20)).all { it.substringAfter(' ') in women })
		assertTrue(generate(5, NamesInput(culture = "russian", gender = "masculine", count = 20)).all { it.substringAfter(' ') in men })
	}

	@Test
	fun `a culture's file holds its lists under their names`() {
		val bytes = "[format]\n{surname} {given}\n\n[feminine-1950]\r\nJané\t4\r\n[feminine]\nMary\t9\nAnn\t3\n\n[surnames-x]\n[surnames]".encodeToByteArray()
		val file = CultureFile(bytes)
		assertEquals(listOf("{surname} {given}"), file.list(bytes, "format"))
		assertEquals(listOf("Jané\t4"), file.list(bytes, "feminine-1950"))
		assertEquals(listOf("Mary\t9", "Ann\t3"), file.list(bytes, "feminine"))
		assertEquals(emptyList(), file.list(bytes, "surnames-x"))
		assertEquals(emptyList(), file.list(bytes, "surnames"))
		assertNull(file.list(bytes, "masculine"))
		assertFailsWith<IllegalStateException> { CultureFile("Mary\t9\n[feminine]\n".encodeToByteArray()) }
		assertFailsWith<IllegalStateException> { CultureFile("\n Mary\t9\n[feminine]\n".encodeToByteArray()) }
		val marked = "﻿\n \r\n[feminine]\nMary\t9\n".encodeToByteArray()
		assertEquals(listOf("Mary\t9"), CultureFile(marked).list(marked, "feminine"))
		assertNull(nameList("atlantean", "feminine"))
		// More cultures than are kept, then the first again once it has been let go.
		listOf("american", "french", "japanese", "russian", "greek", "american").forEach { culture ->
			assertEquals(8, generate(1, NamesInput(culture = culture, era = "1950", count = 8)).size, culture)
		}
		assertEquals(generate(7, NamesInput(culture = "japanese")), generate(7, NamesInput(culture = "japanese")))
		val files = java.io.File("resources/names").list()!!.filter { it.endsWith(".txt") && it != "NOTICE.txt" }.map { it.removeSuffix(".txt") }
		val manifest = java.io.File("manifest.toml").readText()
		assertTrue(files.size > 20 && files.all { "value = \"$it\"" in manifest }, "$files")
	}

	@Test
	fun `surnames are written as they usually are`() {
		val surnames = nameList("american", "surnames")!!
		assertTrue(listOf("O'Brien", "McDonald", "De La Cruz", "St. John").all { it in surnames })
		assertTrue("Mcdonald" !in surnames)
	}

	@Test
	fun `a name is picked as often as it is common`() {
		val list = NameList(listOf("Mary Ann\t99", "Rare\t1", ""))
		val random = Random(5)
		val rare = (1..1000).count { list.pick(random) == "Rare" }
		assertTrue(rare in 1..39)
		assertTrue((1..100).all { list.pick(random, "common") == "Mary Ann" && list.pick(random, "rare") == "Rare" })
		assertEquals("Only", NameList(listOf("Only\t5")).pick(random, "rare"))
		val surnames = nameList("american", "surnames")!!
		assertTrue((1..200).none { surnames.pick(random, "rare") == "Smith" })
		assertTrue((1..200).map { surnames.pick(random, "common") }.toSet().let { "Smith" in it && it.size > 50 })
		assertTrue("Mary Ann" in list)
		assertFailsWith<IllegalStateException> { NameList(listOf("Mary")) }
		assertNull(nameList("american", "nothing"))
	}

	@Test
	fun `the page has a name to add for each, more names, and the options in its state`() {
		val driver = driver().open().fill("culture", "japanese").fill("count", 3).run()
		val state = driver.state<NamesState>()!!
		assertEquals(listOf("japanese", 3, true), state.options.let { listOf(it.culture, it.count, it.surnames) })
		val names = generate(state.seed, state.options)
		assertEquals("Press a name to add it to the encyclopedia as a person.\n\n${names.joinToString("\n") { "- $it" }}\n", driver.page!!.markdown)
		assertEquals(names.indices.map { "add:$it" } + "more", driver.page!!.buttons.map { it.id })
		assertEquals(names, driver.page!!.buttons.filter { it.inline }.map { it.label })
		assertEquals("More names", driver.page!!.buttons.single { !it.inline }.label)
	}

	@Test
	fun `pressing a name adds it as a person and marks it`() {
		val driver = driver().open().fill("count", 2).run()
		val names = driver.state<NamesState>()!!.let { generate(it.seed, it.options) }
		driver.press("add:1")
		assertEquals(listOf("Added ${names[1]} to the encyclopedia"), driver.messages)
		assertEquals(listOf("Storm", "person", names[1]), listOf("project", "type", "name").map { created.single()[it]!!.jsonPrimitive.content })
		assertTrue(driver.page!!.markdown!!.contains("- ${names[1]} (added)"))
		assertEquals(listOf("add:0", "more"), driver.page!!.buttons.map { it.id })
		driver.press("add:0")
		assertEquals(listOf("more"), driver.page!!.buttons.map { it.id })
		assertEquals(3, driver.state<NamesState>()!!.added)
	}

	@Test
	fun `more names are new ones of the same options, none added`() {
		val driver = driver().open().fill("culture", "irish").fill("count", 4).run().press("add:0")
		val before = driver.state<NamesState>()!!
		driver.press("more")
		val after = driver.state<NamesState>()!!
		assertNotEquals(before.seed, after.seed)
		assertEquals(listOf("irish", 4), listOf(after.options.culture, after.options.count))
		assertEquals(0, after.added)
		assertEquals(5, driver.page!!.buttons.size)
	}

	@Test
	fun `a refused entry says why on the page and marks nothing`() {
		val driver = driver("Locked").open().run()
		val page = driver.page
		driver.press("add:0")
		assertEquals(mapOf("" to "Not allowed"), driver.errors)
		assertTrue(driver.messages.isEmpty())
		assertSame(page, driver.page)
		assertTrue(created.isEmpty())
	}

	@Test
	fun `a page whose state is unreadable ends the action, and a name not in the list fails`() {
		val stale = names(ActionRequest("names", "Storm", button = "add:0", state = JsonPrimitive("add:42:0:0")))
		assertEquals("""{"message":"That list of names is out of date; run the action again"}""", stale.toJson())
		assertTrue(created.isEmpty())
		val state = stateOf(NamesState(42, NamesInput(count = 2)))
		assertFailsWith<IllegalStateException> { names(ActionRequest("names", "Storm", button = "add:2", state = state)) }
	}

	/** What the manifest and a page say of a field, but for its default and whether changing it calls the action. */
	private fun described(fields: List<ActionReply.Field>) =
		fields.map { field -> listOf(field.key, field.type, field.label, field.options.map { it.value to it.label }, field.min, field.max) }

	@Test
	fun `the page has the manifest's fields, filled in with the options`() {
		val driver = driver().open()
		val manifest = described(driver.page!!.fields)
		driver.fill("culture", "japanese").fill("surnames", false).run()
		assertEquals(manifest, described(driver.page!!.fields))
		assertEquals(driver.page!!.fields.filter { it.type != "int" }, driver.page!!.fields.filter { it.onChange })
		assertEquals(listOf("japanese", "false"), listOf("culture", "surnames").map { driver.values.getValue(it).jsonPrimitive.content })
	}

	@Test
	fun `changing a choice or toggle makes a new list, and the count waits for more names`() {
		val driver = driver().open().fill("culture", "japanese").fill("count", 4).run().press("add:0")
		val before = driver.state<NamesState>()!!
		driver.fill("count", 2)
		assertEquals(before.seed, driver.state<NamesState>()!!.seed)
		driver.fill("culture", "irish")
		val after = driver.state<NamesState>()!!
		assertEquals("culture", driver.requests.last().changed)
		assertEquals(listOf("irish", 2, 0), listOf(after.options.culture, after.options.count, after.added))
		driver.fill("surnames", false).fill("count", 3).press("more")
		assertEquals(listOf("irish", 3, false), driver.state<NamesState>()!!.options.let { listOf(it.culture, it.count, it.surnames) })
		assertEquals(4, driver.page!!.buttons.size)
	}

	/** The page after pressing [button] on a list of two names, with [input] in its fields, as Hammer 4.0 sends it without a change call. */
	private fun pressed(button: String, vararg input: Pair<String, JsonPrimitive>) =
		names(ActionRequest("names", "Storm", input = JsonObject(mapOf(*input)), button = button, state = stateOf(NamesState(42, NamesInput("japanese", count = 2))))).page!!

	private fun ActionReply.Page.options() = fields.associate { it.key to it.default!!.jsonPrimitive.content }

	private fun ActionReply.Page.names() = Json.decodeFromJsonElement<NamesState>(state!!)

	@Test
	fun `without a change call, more names takes the options, and adding a name keeps the list and them`() {
		val edited = arrayOf("culture" to JsonPrimitive("irish"), "count" to JsonPrimitive(5))
		assertEquals(listOf("irish", 5), pressed("more", *edited).names().options.let { listOf(it.culture, it.count) })
		val added = pressed("add:1", *edited)
		assertEquals(listOf(42L, "japanese", 2, 2), added.names().let { listOf(it.seed, it.options.culture, it.options.count, it.added) })
		assertEquals(generate(42, NamesInput("japanese", count = 2))[1], created.single()["name"]!!.jsonPrimitive.content)
		assertEquals(listOf("irish", "5"), listOf("culture", "count").map { added.options()[it] })
	}

	@Test
	fun `a page without the fields, or with a count out of range, still makes names`() {
		assertEquals(listOf("japanese", 2), pressed("more").names().options.let { listOf(it.culture, it.count) })
		assertEquals(MAX_NAMES, pressed("more", "count" to JsonPrimitive(99_999_999_999)).names().options.count)
		assertEquals(2, pressed("more", "count" to JsonPrimitive("many")).names().options.count)
	}

	@Test
	fun `a count out of range stops more names, but not adding a name`() {
		val driver = driver().open().fill("count", 2).run()
		val state = driver.state<NamesState>()!!
		driver.fill("count", MAX_NAMES + 1).press("more")
		assertEquals(setOf("count"), driver.errors.keys)
		driver.press("add:1")
		assertTrue(driver.errors.isEmpty())
		assertEquals(generate(state.seed, state.options)[1], created.single()["name"]!!.jsonPrimitive.content)
	}
}

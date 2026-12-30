// Fantasy names: an action whose page makes up names in a style, each with a button that adds it to
// the project's encyclopedia as a person. The page's state holds the list's seed and options, so
// pressing a name rebuilds the same list, marking the names already added.
//
// Each style is a directory, resources/styles/<style>/, of lists of real names for its made-up ones to
// sound like, a name on each line: feminine.txt and masculine.txt, and any others its format names.
// A full name follows format-feminine.txt or format-masculine.txt, or format.txt for both, such as
// "{given} ap {masculine}" or "{given} of {places}", where {given} is a name of the kind asked for,
// and any other part one like those of the list of that name. resources/styles/everyday.txt holds
// today's names, in lower case, which are never made up. Adding a style is a directory and an option
// in the manifest's style field and in STYLES.
import hammer.ActionReply
import hammer.ActionReply.Button
import hammer.ActionReply.Field
import hammer.ActionReply.Page
import hammer.ActionRequest
import hammer.OperationException
import hammer.input
import hammer.ops.EntryKind
import hammer.ops.Hammer
import hammer.resourceText
import hammer.state
import hammer.stateOf
import kotlin.random.Random
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

const val MAX_NAMES = 20

@Serializable
class NamesInput(
	val style: String = "elvish",
	val gender: String = "any",
	val count: Int = 8,
	val bynames: Boolean = true,
)

/**
 * Makes up names that sound like [names]: each letter is one that follows the three before it
 * somewhere in them, as often as it does there.
 */
class NameMaker(names: List<String>) {
	private val following = HashMap<String, StringBuilder>()
	private val lengths: IntRange

	init {
		if (names.isEmpty()) error("A style has an empty list of names")
		for (name in names) {
			val letters = START + name.lowercase() + END
			for (i in START.length until letters.length) {
				following.getOrPut(letters.substring(i - START.length, i), ::StringBuilder).append(letters[i])
			}
		}
		// As long as all but the shortest and longest tenths of the names.
		val sorted = names.map { it.length }.sorted()
		lengths = maxOf(4, sorted[sorted.size / 10])..maxOf(4, sorted[sorted.size * 9 / 10])
	}

	/** A name of a usual length that [taken] does not hold, or after many tries, any name. */
	fun make(random: Random, taken: (String) -> Boolean = { false }): String {
		var name = ""
		repeat(200) {
			val letters = StringBuilder(START)
			while (letters.last() != END && letters.length < 40) {
				letters.append(following.getValue(letters.substring(letters.length - START.length)).random(random))
			}
			name = letters.trim { it == '^' || it == END }.toString()
			if (name.length in lengths && !taken(name)) return name.capital()
		}
		return name.capital()
	}

	private fun String.capital() = replaceFirstChar { it.uppercase() }

	private companion object {
		const val START = "^^^"
		const val END = '$'
	}
}

/** The style's names in `<file>.txt`, or null when it has none. */
fun realNames(style: String, file: String): List<String>? =
	resourceText("styles/$style/$file.txt")?.lines()?.filter { it.isNotBlank() }?.takeUnless { it.isEmpty() }

/** The names [seed] gives for [input]: none of them real or everyday, and no part of them twice. */
fun generate(seed: Long, input: NamesInput): List<String> {
	val style = input.style
	val taken = HashSet<String>()
	resourceText("styles/everyday.txt")?.lineSequence()?.let(taken::addAll)
	// Each list's maker, or null for a list the style lacks.
	val makers = HashMap<String, NameMaker?>()
	fun maker(list: String) = makers.getOrPut(list) {
		realNames(style, list)?.let { names ->
			names.mapTo(taken) { it.lowercase() }
			NameMaker(names)
		}
	}
	if (maker("feminine") == null || maker("masculine") == null) error("There are no names in that style")
	val random = Random(seed)
	fun make(list: String): String {
		val maker = maker(list) ?: error("The style's format asks for names it has none of")
		return maker.make(random, taken::contains).also { taken += it.lowercase() }
	}

	val kinds = listOf("feminine", "masculine").filter { input.gender == "any" || input.gender == it }.ifEmpty { listOf("feminine", "masculine") }
	val formats = kinds.associateWith { kind ->
		val format = if (input.bynames) resourceText("styles/$style/format-$kind.txt") ?: resourceText("styles/$style/format.txt") else null
		format?.trim() ?: "{given}"
	}
	return List(input.count.coerceIn(1, MAX_NAMES)) {
		val kind = kinds.random(random)
		val name = PART.replace(formats.getValue(kind)) { part ->
			make(part.groupValues[1].let { if (it == "given") kind else it })
		}
		// An ending may add a third of a name's last letter, as "sson" does to Magnus.
		TRIPLED.replace(name) { it.value.take(2) }
	}
}

private val PART = Regex("\\{([a-z]+)\\}")
private val TRIPLED = Regex("(\\p{L})\\1\\1")

/** What a page of names is made from: the seed and options that give its names, and those added, as bits. */
@Serializable
class NamesState(val seed: Long, val options: NamesInput, val added: Int = 0) {
	fun isAdded(index: Int) = added and (1 shl index) != 0
}

private val STYLES = listOf(
	Field.Option("elvish", "Elvish (Welsh)"),
	Field.Option("high-elvish", "High Elvish (Finnish)"),
	Field.Option("dwarvish", "Dwarvish (Old Norse)"),
	Field.Option("old-kingdom", "Old kingdom (Old English)"),
	Field.Option("imperial", "Imperial (Latin)"),
	Field.Option("mythic", "Mythic (Ancient Greek)"),
	Field.Option("highland", "Highland (Gaelic)"),
	Field.Option("forest", "Forest (Slavic)"),
	Field.Option("orcish", "Orcish"),
)

private val GENDERS = listOf(
	Field.Option("any", "Any"),
	Field.Option("feminine", "Feminine"),
	Field.Option("masculine", "Masculine"),
)

/**
 * The manifest's fields, starting with [options]. Changing a choice or the toggle makes a new list at once
 * from Hammer 4.1, and before it, or for the count, More names does.
 */
private fun fields(options: NamesInput) = listOf(
	Field.choice("style", "Style", STYLES, default = options.style, onChange = true),
	Field.choice("gender", "Given names", GENDERS, default = options.gender, onChange = true),
	Field.int("count", "How many", default = options.count, min = 1, max = MAX_NAMES),
	Field.bool("bynames", "With second names", default = options.bynames, onChange = true),
)

/**
 * The options in the page's fields, each as [last] has it when the page lacks it, as one from an earlier
 * version does. A change call comes before Hammer checks the count.
 */
private fun ActionRequest.options(last: NamesInput): NamesInput {
	fun value(key: String) = input[key] as? JsonPrimitive
	fun text(key: String) = value(key)?.takeIf { it.isString }?.content
	return NamesInput(
		style = text("style") ?: last.style,
		gender = text("gender") ?: last.gender,
		count = value("count")?.takeUnless { it.isString }?.longOrNull?.coerceIn(1, MAX_NAMES.toLong())?.toInt() ?: last.count,
		bynames = value("bynames")?.booleanOrNull ?: last.bynames,
	)
}

/** The page listing [names] from [state], those added marked, with a button to add each of the rest, and [options] in its fields. */
fun page(
	state: NamesState,
	names: List<String> = generate(state.seed, state.options),
	options: NamesInput = state.options,
	message: String? = null,
): ActionReply {
	val list = names.withIndex().joinToString("\n") { (i, name) -> if (state.isAdded(i)) "- $name (added)" else "- $name" }
	// Adding a name takes nothing from the fields, so what is in them does not stop it.
	val buttons = names.withIndex().filterNot { state.isAdded(it.index) }.map { (i, name) -> Button("add:$i", name, inline = true, validate = false) }
	return ActionReply(
		Page(
			markdown = "Press a name to add it to the encyclopedia as a person.\n\n$list\n",
			fields = fields(options),
			buttons = buttons + Button("more", "More names"),
			state = stateOf(state),
		),
		message,
	)
}

fun names(request: ActionRequest): ActionReply {
	val button = request.button
	if (button == null && request.changed == null) return page(NamesState(Random.nextLong(), request.input()))
	val state = request.state<NamesState>() ?: return ActionReply.message("That list of names is out of date; run the action again")
	val options = request.options(state.options)
	// A button's id is "add:<index>", or "more"; a field changed has none.
	if (button?.startsWith("add:") != true) return page(NamesState(Random.nextLong(), options))
	val names = generate(state.seed, state.options)
	val index = button.removePrefix("add:").toIntOrNull()?.takeIf { it in names.indices } ?: error("That name is no longer in the list")
	val name = names[index]
	return try {
		Hammer.entry.create(request.project, name, EntryKind.Person, text = "")
		page(NamesState(state.seed, state.options, state.added or (1 shl index)), names, options, "Added $name to the encyclopedia")
	} catch (e: OperationException) {
		ActionReply(errors = mapOf("" to e.message.orEmpty()))
	}
}

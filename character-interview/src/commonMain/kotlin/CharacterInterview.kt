// Character interview: an action that puts one of the sets of questions in resources/sets/ to a
// character, a page at a time, then writes the answers into a new encyclopedia entry for them, or adds
// them to the end of one they already have. Every page's state is the whole run, so each call starts from
// the request alone, and Hammer can keep a run the user leaves (`keep` in the manifest) and pick it up later.
import hammer.ActionReply
import hammer.ActionReply.Button
import hammer.ActionReply.Field
import hammer.ActionReply.Open
import hammer.ActionReply.Page
import hammer.ActionRequest
import hammer.EntityRef
import hammer.OperationException
import hammer.input
import hammer.markdownText
import hammer.ops.EntryKind
import hammer.ops.Hammer
import hammer.state
import hammer.stateOf
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** The interviews by id, each resources/sets/<id>.md, in the order the set field offers them. */
val SETS = mapOf("quick" to "Quick", "full" to "Full", "proust" to "Proust questionnaire")

const val DEFAULT_SET = "quick"

/** The longest name Hammer takes for an entry. */
const val MAX_NAME = 64

/** The `to` field's options: whether the answers go to a new entry or one already there. */
private const val NEW = "new"
private const val EXISTING = "existing"

// The steps of a run. A page of questions follows for each of the set's, then the review. The first page also
// says who the character is; CHARACTER follows it only where Hammer, before 4.1, made no call when the
// destination changed, so the page lacked the name or the picker.
private const val FIRST = 0
private const val CHARACTER = 1
private const val FIRST_QUESTIONS = 2

/**
 * A run of the interview. [step] is the page showing: where the answers go, who the character is, and the
 * set, then each page of the set's questions, and the review. [name] is a new entry's; when [existing],
 * the answers go to [entry], named [entryName], instead. Each keeps its own when the user switches, as each
 * set does its [answers], which are by `<set>/<question number>`. [run] says the first page has Hammer's Run,
 * as the manifest's page keeps it when a change replaces it, so it needs no Next.
 */
@Serializable
data class Interview(
	val name: String,
	val set: String,
	val step: Int,
	val answers: Map<String, String> = emptyMap(),
	val existing: Boolean = false,
	val entry: EntityRef? = null,
	val entryName: String = "",
	val run: Boolean = false,
) {
	val character: String get() = if (existing) entryName else name

	fun answer(question: Question): String? = answers["$set/${question.number}"]?.trim()?.ifEmpty { null }
}

/**
 * The input of the first page, and of the one saying who the character is, which has no [to]: [name] for a
 * new entry, null when the page lacks it, and [entry] for an existing one.
 */
@Serializable
private class Character(val to: String? = null, val name: String? = null, val entry: EntityRef? = null, val set: String? = null)

private val QuestionSet.reviewStep get() = FIRST_QUESTIONS + pages.size

fun interview(request: ActionRequest): ActionReply {
	// No button: Run on the manifest's page, which is Next there, or a change of the destination. That page has
	// no state until a change replaces it.
	val button = request.button ?: if (request.changed == null) "next" else "change"
	val untouched = request.button == null && request.state == null
	val saved = (if (untouched) Interview("", DEFAULT_SET, FIRST, run = request.changed != null) else request.state<Interview>())
		?: return restart(recover(request.state))
	if (saved.set !in SETS) return restart(saved.copy(set = DEFAULT_SET))
	val review = questionSet(saved.set).reviewStep
	if (saved.step !in FIRST..review) return restart(saved)
	val interview = saved.taking(request)
	return when {
		button == "back" -> show(interview.copy(step = if (interview.step <= FIRST_QUESTIONS) FIRST else interview.step - 1))
		button == "next" && interview.step == FIRST && (if (interview.existing) "entry" else "name") !in request.input ->
			show(interview.copy(step = CHARACTER, run = false))
		button == "next" && interview.step < FIRST_QUESTIONS -> begin(request.project, interview.copy(run = false))
		button == "next" -> show(interview.copy(step = minOf(interview.step + 1, review)))
		button == "write" && interview.step == review ->
			if (interview.existing) append(request.project, interview) else create(request.project, interview)
		else -> show(interview)
	}
}

/** [interview] back on the first page, saying that it could not carry on. */
private fun restart(interview: Interview) = ActionReply(
	firstPage(interview.copy(step = FIRST, run = false)),
	"This interview could not carry on from where it was left, so it starts again here",
)

/** This run with what [request] has for the page it is on. */
private fun Interview.taking(request: ActionRequest): Interview = when (step) {
	FIRST, CHARACTER -> {
		val character = request.input<Character>()
		copy(
			existing = character.to?.let { it == EXISTING } ?: existing,
			name = character.name?.trim() ?: name,
			entry = if ("entry" in request.input) character.entry else entry,
			set = character.set?.takeIf { it in SETS } ?: set,
		)
	}
	else -> answering(request.input)
}

/** The first page of questions for [interview]'s character; or what is wrong with the name or the entry picked. */
private fun begin(project: String, interview: Interview): ActionReply {
	if (!interview.existing) {
		nameProblem(interview.name)?.let { return ActionReply(errors = mapOf("name" to it)) }
		return show(interview.copy(step = FIRST_QUESTIONS))
	}
	val entry = interview.entry?.takeIf { it.kind == "entry" } ?: return ActionReply(errors = mapOf("entry" to "Pick a character"))
	return try {
		show(interview.copy(entryName = Hammer.entry.read(project, entry.id).name, step = FIRST_QUESTIONS))
	} catch (e: OperationException) {
		ActionReply(errors = mapOf("entry" to e.message.orEmpty()))
	}
}

/** Why Hammer would refuse [name], already trimmed, as an entry's name, or null. */
fun nameProblem(name: String): String? {
	val refused = LinkedHashSet<String>()
	var at = 0
	while (at < name.length) {
		val size = if (name[at].isHighSurrogate() && name.getOrNull(at + 1)?.isLowSurrogate() == true) 2 else 1
		val character = name.substring(at, at + size)
		if (!allowedInName(character)) refused += character
		at += size
	}
	return when {
		name.isEmpty() -> "Enter a name"
		name.length > MAX_NAME -> "A name is at most $MAX_NAME characters"
		refused.isNotEmpty() -> "A name cannot have ${refused.joinToString(" ")}"
		name.endsWith('.') -> "A name cannot end with a dot"
		else -> null
	}
}

/** Whether Hammer takes [character], one char or a surrogate pair, in a name. */
private fun allowedInName(character: String): Boolean {
	val first = character[0]
	if (character.length == 1) return first.isLetter() || first in '0'..'9' || first in NAME_MARKS
	// Past U+FFFF Hammer takes only letters, which Kotlin cannot pick out here, so this takes the ranges they
	// lie in: below U+1F000 (old scripts and mathematical letters, among a few symbols Hammer refuses) and
	// planes 2 and 3 (ideographs). Emoji and other symbols fill U+1F000 to U+1FFFF.
	val code = 0x10000 + ((first.code - 0xD800) shl 10) + (character[1].code - 0xDC00)
	return code < 0x1F000 || code in 0x20000..0x3FFFF
}

/** What an entry's name may have besides letters and digits; `~` is not among them. */
private const val NAME_MARKS = " +_'-.,!?:()&\"/\\*|<>’“”"

/** This run with the answers on its page of questions taken from [input], those left blank removed. */
private fun Interview.answering(input: JsonObject): Interview {
	val page = questionSet(set).pages.getOrNull(step - FIRST_QUESTIONS) ?: return this
	val answers = answers.toMutableMap()
	for (question in page.questions) {
		val value = (input["q${question.number}"] as? JsonPrimitive)?.contentOrNull?.trim() ?: continue
		val key = "$set/${question.number}"
		if (value.isEmpty()) answers.remove(key) else answers[key] = value
	}
	return copy(answers = answers)
}

/** What a [state] that does not read as a run still says: the name, the set if it still exists, and the answers. */
private fun recover(state: JsonElement?): Interview {
	val fields = state as? JsonObject
	fun text(value: JsonElement?) = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
	val answers = (fields?.get("answers") as? JsonObject)?.entries?.mapNotNull { (key, value) -> text(value)?.let { key to it } }
	return Interview(
		text(fields?.get("name")).orEmpty().trim(),
		text(fields?.get("set"))?.takeIf { it in SETS } ?: DEFAULT_SET,
		FIRST,
		answers.orEmpty().toMap(),
	)
}

private fun show(interview: Interview): ActionReply {
	val set = questionSet(interview.set)
	return ActionReply(
		when (interview.step) {
			FIRST -> firstPage(interview)
			CHARACTER -> characterPage(interview)
			set.reviewStep -> reviewPage(interview, set)
			else -> questionPage(interview, set)
		},
	)
}

/**
 * The manifest's page, filled in from [interview], with a picker in place of the name for an existing entry;
 * titled as Hammer titles that page. Neither is required, so that before Hammer 4.1 the user can still change
 * where the answers go without filling in the one shown; [begin] checks them.
 */
private fun firstPage(interview: Interview) = Page(
	fields = listOf(
		Field.choice(
			"to",
			"Write the answers to",
			listOf(Field.Option(NEW, "A new entry"), Field.Option(EXISTING, "An existing entry")),
			default = if (interview.existing) EXISTING else NEW,
			onChange = true,
		),
	) + characterFields(interview, required = false),
	buttons = if (interview.run) emptyList() else listOf(Button("next", "Next", primary = true)),
	state = stateOf(interview),
)

/** The page saying who the character is, for a first page that lacked the name or the picker. */
private fun characterPage(interview: Interview) = Page(
	fields = characterFields(interview, required = true),
	buttons = listOf(
		Button("back", "Back", validate = false),
		Button("next", "Next", primary = true),
	),
	state = stateOf(interview),
)

/** Who the character is, by a new entry's name or picking an existing one, and the set. */
private fun characterFields(interview: Interview, required: Boolean) = listOf(
	if (interview.existing) {
		Field.entity(
			"entry", "Character", required = required,
			kinds = listOf("entry"), entryTypes = listOf("person"), default = interview.entry,
		)
	} else {
		Field.text("name", "Name", required = required, default = interview.name)
	},
	Field.choice("set", "Interview", setOptions(), default = interview.set),
)

private fun setOptions(): List<Field.Option> =
	SETS.map { (id, title) -> Field.Option(id, "$title (${questionSet(id).questions.size} questions)") }

private fun questionPage(interview: Interview, set: QuestionSet): Page {
	val number = interview.step - FIRST_QUESTIONS + 1
	val page = set.pages[number - 1]
	val last = number == set.pages.size
	return Page(
		title = "${interview.character}: ${page.heading} ($number of ${set.pages.size})",
		markdown = page.intro,
		fields = page.questions.map {
			Field.text("q${it.number}", it.text, default = interview.answer(it), multiline = true)
		},
		buttons = listOf(
			Button("back", "Back", validate = false),
			Button("next", if (last) "Review" else "Next", primary = true),
		),
		state = stateOf(interview),
	)
}

/**
 * What will be written. Creating an entry with nothing answered is allowed, since one with only the name is
 * still one the user may want, as the name generators add; an existing entry then has nothing to gain.
 */
private fun reviewPage(interview: Interview, set: QuestionSet): Page {
	val text = entryText(interview, set)
	val (markdown, write) = when {
		!interview.existing ->
			text.ifEmpty { "No question has an answer, so the entry for ${markdownText(interview.name)} will have no text." } to "Create entry"
		text.isEmpty() -> "No question has an answer, so there is nothing to add to the entry." to null
		else -> "*This will be added to the end of the entry, after the text it already has.*\n\n$text" to "Add to entry"
	}
	return Page(
		title = "${interview.character}: Review",
		markdown = markdown,
		buttons = listOfNotNull(
			Button("back", "Back", validate = false),
			write?.let { Button("write", it, primary = true) },
		),
		state = stateOf(interview),
	)
}

/** The answers as an entry has them: for each page with answers its heading, then each answered question in bold and its answer. */
fun entryText(interview: Interview, set: QuestionSet): String = buildString {
	for (page in set.pages) {
		val answered = page.questions.mapNotNull { question -> interview.answer(question)?.let { question to it } }
		if (answered.isEmpty()) continue
		append("## ${page.heading}\n\n")
		for ((question, answer) in answered) append("**${question.text}**\n\n${answerMarkdown(answer)}\n\n")
	}
}.trimEnd()

/**
 * [answer] as it goes under its question: as typed, line for line, but with its headings moved down, in step,
 * until the highest is `###`, so that under the page's `##` a heading in an answer cannot start a section of the
 * entry; and a code fence it leaves open closed, so that it cannot take in the questions after it. Text over
 * a line of `=` is a heading in Hammer, so it is written with `#` to be moved down with the rest. Lines in a
 * fenced code block are left alone.
 */
private fun answerMarkdown(answer: String): String {
	val lines = answer.lines()
	val fences = readFences(lines)
	val fenced = fences.fenced
	val levels = IntArray(lines.size)
	// The lines of each heading over a line of `=`, and those lines of `=`.
	val setext = BooleanArray(lines.size)
	val underlines = BooleanArray(lines.size)
	for ((index, line) in lines.withIndex()) {
		if (fenced[index]) continue
		levels[index] = headingLevel(line)
		if (!SETEXT_EQUALS.matches(line)) continue
		var first = index
		while (first > 0 && !fenced[first - 1] && !underlines[first - 1] && isParagraphText(lines[first - 1])) first--
		// Text right after a list item's line is the item's, which no underline makes a heading.
		if (first == index || first > 0 && !fenced[first - 1] && LIST_ITEM_START.containsMatchIn(lines[first - 1])) continue
		for (heading in first until index) {
			levels[heading] = 1
			setext[heading] = true
		}
		underlines[index] = true
	}
	val shift = 3 - (levels.filter { it > 0 }.minOrNull() ?: 3)
	val nested = if (shift <= 0) lines else lines.indices.mapNotNull { index ->
		val line = lines[index]
		val level = levels[index]
		when {
			underlines[index] -> null
			setext[index] -> "#".repeat(1 + shift) + " " + line.trim().let { text ->
				ATX_CLOSING.find(text)?.let { text.substring(0, it.range.first) + it.value.replaceFirst("#", "\\#") } ?: text
			}
			level == 0 -> line
			else -> {
				val indent = line.length - line.trimStart(' ').length
				line.substring(0, indent) + "#".repeat(minOf(shift, 6 - level)) + line.substring(indent)
			}
		}
	}
	return nested.joinToString("\n") + fences.closing
}

/** The level of the ATX heading [line] is, or 0 when it is not one: up to three spaces, `#` to `######`, then a space or nothing. */
private fun headingLevel(line: String): Int {
	val text = line.trimStart(' ')
	if (line.length - text.length > 3) return 0
	val level = text.takeWhile { it == '#' }.length
	val after = text.getOrNull(level)
	return if (level in 1..6 && (after == null || after == ' ' || after == '\t')) level else 0
}

/** The run of three or more backticks or tildes that [line] opens a code fence with, after up to three spaces, or null. */
private fun fenceMarker(line: String): String? {
	val text = line.trimStart(' ')
	if (line.length - text.length > 3 || text.isEmpty() || text[0] != '`' && text[0] != '~') return null
	val run = text.takeWhile { it == text[0] }
	// A backtick fence's info string cannot have a backtick: such a line is a code span.
	return run.takeIf { it.length >= 3 && !(run[0] == '`' && text.indexOf('`', run.length) >= 0) }
}

/**
 * Which of a text's lines are [fenced], in a code fence or its markers, and the line [closing] a fence left
 * open, after a line break; empty when there is none.
 */
private class Fences(val fenced: BooleanArray, val closing: String)

/** The fences in [lines], as Hammer's editor (ComposeTextEditor's walkFences) reads them. */
private fun readFences(lines: List<String>): Fences {
	val fenced = BooleanArray(lines.size)
	var open: Fence? = null
	for ((index, line) in lines.withIndex()) {
		val fence = open
		val body = fence?.contentOf(line)
		if (fence == null || body == null) {
			open = openedFence(line)
			fenced[index] = open != null
		} else {
			fenced[index] = true
			if (closesFence(body, fence.marker)) open = null
		}
	}
	return Fences(fenced, open?.closing?.let { "\n$it" }.orEmpty())
}

/** The fence [line] opens, or null. */
private fun openedFence(line: String): Fence? {
	val container = FENCE_CONTAINER.find(line)!!
	val rest = line.substring(container.value.length)
	return fenceMarker(rest)?.let { marker ->
		Fence(marker, rest.takeWhile { it == ' ' }, container.groupValues[1].count { it == '>' }, container.groupValues[2].length)
	}
}

/**
 * A fence opened with [marker] after [indent], inside so many [quotes] and a list item whose content starts at
 * [itemOffset] (0 for none). Hammer only takes a fence to be in a list item when it opens on the item's first
 * line; one on a line of its own below that runs on past the item.
 */
private class Fence(val marker: String, private val indent: String, private val quotes: Int, private val itemOffset: Int) {
	/** The line that closes it, or null when its quote or list item does: a closing line after that would open another. */
	val closing: String? get() = if (quotes == 0 && itemOffset == 0) indent + marker else null

	/** [line] without the markers and indent of what the fence is in, or null when that has ended. */
	fun contentOf(line: String): String? {
		// The same as ` {0,3}>[ ]?` for each quote, but with one way to match the spaces between two: with two
		// ways, a line that does not match takes twice as long for each quote.
		val quoted = if (quotes == 0) "" else Regex("^ {0,3}>(?: {0,4}>){${quotes - 1}}[ ]?").find(line)?.value ?: return null
		val body = line.substring(quoted.length)
		val ended = body.isNotBlank() && body.length - body.trimStart(' ').length < itemOffset
		return if (ended) null else body.drop(itemOffset)
	}
}

/** Quote markers, then a list item's marker, that a fence opens after. */
private val FENCE_CONTAINER = Regex("""^((?: {0,3}>[ ]?)*)([ \t]*(?:[-*+]|\d{1,9}[.)])[ \t]+)?""")

/** Whether [line] closes the fence [open] opened: as long a run of its character or longer, and nothing else. */
private fun closesFence(line: String, open: String): Boolean {
	val marker = fenceMarker(line) ?: return false
	return marker[0] == open[0] && marker.length >= open.length && line.trimStart(' ').substring(marker.length).isBlank()
}

/** Whether [line] is a paragraph's text in Hammer, not the start of another block. */
private fun isParagraphText(line: String): Boolean =
	line.isNotBlank() && !line.startsWith("    ") && !line.startsWith("\t") && !line.trimStart().startsWith(">") &&
		!LIST_ITEM_START.containsMatchIn(line) && headingLevel(line) == 0 && !THEMATIC_BREAK.matches(line)

private val SETEXT_EQUALS = Regex("""^ {0,3}=+[ \t]*$""")
private val LIST_ITEM_START = Regex("""^[ \t]*(?:[-*+]|\d{1,9}[.)])(?:[ \t]|$)""")
private val THEMATIC_BREAK = Regex("""^ {0,3}([-*_])(?:[ \t]*\1){2,}[ \t]*$""")

/** A closing run of `#`, which a heading written with `#` would drop as markup. */
private val ATX_CLOSING = Regex("""(?:^|[ \t]+)#+[ \t]*$""")

private fun create(project: String, interview: Interview): ActionReply = try {
	val text = entryText(interview, questionSet(interview.set))
	val entry = Hammer.entry.create(project, interview.name, EntryKind.Person, text)
	ActionReply(message = "Added ${interview.name} to the encyclopedia", open = Open("entry", entry.id))
} catch (e: OperationException) {
	ActionReply(errors = mapOf("" to e.message.orEmpty()))
}

/** Adds the answers to the end of the entry picked, or shows the review again when there are none. */
private fun append(project: String, interview: Interview): ActionReply {
	val added = entryText(interview, questionSet(interview.set))
	val id = interview.entry?.id
	if (id == null || added.isEmpty()) return show(interview)
	return try {
		// An update replaces the whole text, so it is read here, not when the entry was picked: the user may
		// have written more since.
		val entry = Hammer.entry.read(project, id)
		Hammer.entry.update(project, id, appended(entry.text, added))
		ActionReply(message = "Added the interview to ${entry.name}", open = Open("entry", id))
	} catch (e: OperationException) {
		ActionReply(errors = mapOf("" to e.message.orEmpty()))
	}
}

/** [text] with [added] after a blank line, closing a code fence it leaves open, which would take [added] in. */
private fun appended(text: String, added: String): String {
	if (text.isBlank()) return added
	return text.trimEnd() + readFences(text.lines()).closing + "\n\n" + added
}

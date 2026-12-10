// Encyclopedia Import: copies entries from another project into the one it runs in, each with its text, tags,
// aliases, and images, in order with the primary first. Entries whose type and name are already here are
// skipped, so running it again after a stop, or after adding to the old book, copies only what is missing.
import hammer.ActionReply
import hammer.ActionReply.Button
import hammer.ActionReply.Field
import hammer.ActionReply.Page
import hammer.ActionRequest
import hammer.IMAGE_REFERENCE_PREFIX
import hammer.OperationException
import hammer.callJson
import hammer.callJsonText
import hammer.input
import hammer.ops.EntryKind
import hammer.ops.EntrySummary
import hammer.ops.Hammer
import hammer.progress
import hammer.state
import hammer.stateOf
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** What to copy: the project to copy from, one entry type or [ALL], and a tag, or blank for any. */
@Serializable
data class Selection(val from: String = "", val type: String = ALL, val tag: String? = null)

/**
 * A copy under way, carried from one call to the next: the entries left, in order, what is done, and the
 * images copied so far, or that could not be, by their id there, so each is fetched once in the whole run.
 */
@Serializable
data class Run(
	val selection: Selection,
	val total: Int,
	val left: List<Int>,
	val copied: Int = 0,
	val images: Map<Int, Int> = emptyMap(),
	val failed: Map<Int, String> = emptyMap(),
	val problems: List<String> = emptyList(),
)

internal const val ALL = "all"

private const val TITLE = "Encyclopedia Import"

/** The most names a page lists before saying how many more there are. */
internal const val MAX_LISTED = 40

/** The most problems a report lists; the state carries them between batches. */
internal const val MAX_PROBLEMS = 100

/**
 * How much one call copies before asking to continue. A call has a fixed fuel budget, and memory the
 * module allocates is freed only when the call returns, so a large encyclopedia is copied in batches.
 */
internal const val BATCH_ENTRIES = 100
internal const val BATCH_BYTES = 24 shl 20
internal var batchEntries = BATCH_ENTRIES
internal var batchBytes = BATCH_BYTES

private val TYPES = listOf(
	EntryKind.Person to "People",
	EntryKind.Place to "Places",
	EntryKind.Thing to "Things",
	EntryKind.Event to "Events",
	EntryKind.Idea to "Ideas",
)

fun importEncyclopedia(request: ActionRequest): ActionReply = try {
	when (request.button) {
		"preview" -> preview(request, request.input())
		"copy" -> request.state<Selection>()?.let { start(request, it) }
		"continue" -> request.state<Run>()?.let { copyBatch(request, it) }
		"stop" -> request.state<Run>()?.let(::report)
		// Opening, Back, or a button no page of this version has.
		else -> null
	} ?: pickPage(request, request.state<Selection>() ?: Selection())
} catch (e: OperationException) {
	ActionReply(errors = mapOf("" to (e.message ?: "Hammer could not read the projects")))
}

private fun otherProjects(request: ActionRequest) =
	Hammer.project.list().projects.filter { it.name != request.project && it.projectId != request.project }.map { it.name }

private fun pickPage(request: ActionRequest, selection: Selection): ActionReply {
	val projects = otherProjects(request)
	if (projects.isEmpty()) return ActionReply.message("There is no other project to copy from")
	return ActionReply(
		Page(
			title = TITLE,
			markdown = "Copy encyclopedia entries from another project into **${markdownText(request.project)}**. " +
				"Entries with the same name and type as one here are skipped.",
			fields = listOf(
				Field.choice("from", "From", projects.map { Field.Option(it, it) }, default = selection.from.takeIf { it in projects } ?: projects.first()),
				Field.choice(
					"type",
					"Entries",
					listOf(Field.Option(ALL, "Every type")) + TYPES.map { (kind, label) -> Field.Option(kind.value, label) },
					default = selection.type,
				),
				Field.text("tag", "Only with the tag", hint = "Leave blank for any", default = selection.tag),
			),
			buttons = listOf(Button("preview", "Next", primary = true)),
		),
	)
}

/**
 * What [selection] would copy: the entries to add, those skipped because one of the same type and name is
 * here already or earlier in the list, and those of a type this plugin does not know.
 */
private class Plan(val copy: List<EntrySummary>, val existing: List<EntrySummary>, val repeated: List<EntrySummary>, val unknown: List<EntrySummary>)

private fun plan(request: ActionRequest, selection: Selection): Plan {
	val type = TYPES.firstOrNull { it.first.value == selection.type }?.first
	val tag = selection.tag.orEmpty().trim().removePrefix("#").ifBlank { null }
	val source = Hammer.entry.list(selection.from, type, tag).entries
	// Not by tag: an entry here blocks one of its type and name whatever its tags.
	val here = Hammer.entry.list(request.project, type).entries.mapTo(mutableSetOf(), ::key)
	val (known, unknown) = source.partition { it.type != EntryKind.Unknown }
	val (existing, fresh) = known.partition { key(it) in here }
	val seen = mutableSetOf<String>()
	val (copy, repeated) = fresh.partition { seen.add(key(it)) }
	return Plan(copy, existing, repeated, unknown)
}

private fun key(entry: EntrySummary) = "${entry.type.value}:${entry.name.trim().lowercase()}"

private fun preview(request: ActionRequest, selection: Selection): ActionReply {
	if (selection.from == request.project) return ActionReply(errors = mapOf("from" to "Pick another project."))
	val plan = plan(request, selection)
	val from = "**${markdownText(selection.from)}**"
	val markdown = buildString {
		fun skipped(entries: List<EntrySummary>, why: String) {
			if (entries.isNotEmpty()) append("\n\n${count(entries.size, "entry has", "entries have")} the same name and type as $why:\n\n${nameList(entries)}")
		}
		if (plan.copy.isEmpty()) {
			append("There is nothing in $from to copy")
			append(if (plan.existing.isEmpty() && plan.unknown.isEmpty()) " that matches." else ".")
		} else {
			append("${count(plan.copy.size, "entry", "entries")} to copy from $from:\n\n")
			append(nameList(plan.copy))
		}
		skipped(plan.existing, "one here, and will be skipped")
		skipped(plan.repeated, "another in $from, and only the first is copied")
		if (plan.unknown.isNotEmpty()) {
			append("\n\n${count(plan.unknown.size, "entry is", "entries are")} of a type this plugin does not know, and will be skipped.")
		}
		if (plan.copy.isNotEmpty()) {
			append("\n\n*Each entry keeps its text, tags, aliases, and images. Its scene references and timeline places belong to the old book and are not copied.*")
		}
	}
	val back = Button("back", "Back", validate = false)
	val buttons = if (plan.copy.isEmpty()) listOf(back) else listOf(back, Button("copy", "Copy ${count(plan.copy.size, "entry", "entries")}", primary = true))
	return ActionReply(Page(title = TITLE, markdown = markdown, buttons = buttons, state = stateOf(selection)))
}

/** Starts copying what [selection] picks, listing it again so anything added or copied since the preview counts. */
private fun start(request: ActionRequest, selection: Selection): ActionReply {
	val entries = plan(request, selection).copy.map { it.id }
	return copyBatch(request, Run(selection, entries.size, entries))
}

/** Copies the next batch of [run]'s entries, then shows the report, or how far it got with a Continue button. */
private fun copyBatch(request: ActionRequest, run: Run): ActionReply {
	val from = run.selection.from
	val images = ImageCopier(from, request.project, run.images, run.failed)
	var copied = run.copied
	val problems = run.problems.toMutableList()
	var done = 0
	for (id in run.left) {
		if (done >= batchEntries || images.bytes >= batchBytes) break
		val finished = run.total - run.left.size + done
		done++
		var name = "Entry $id"
		try {
			val entry = Hammer.entry.read(from, id)
			name = entry.name
			progress(finished.toDouble() / run.total, "Copying ${entry.name}")
			val failures = linkedMapOf<Int, String>()
			val text = rewriteImages(entry.text) { images.copy(it, failures) }
			val created = Hammer.entry.create(request.project, entry.name, entry.type, text, entry.tags, entry.aliases)
			copied++
			for (image in entry.images.orEmpty()) images.attach(image, created.id, failures)
			if (failures.isNotEmpty()) {
				val reasons = failures.values.distinct().joinToString("; ") { markdownText(it) }
				problems += "**${markdownText(name)}**: ${count(failures.size, "image", "images")} could not be copied ($reasons)"
			}
		} catch (e: OperationException) {
			problems += "**${markdownText(name)}**: ${markdownText(e.message ?: "could not be copied")}"
		}
	}
	val next = run.copy(
		left = run.left.drop(done),
		copied = copied,
		images = images.copies,
		failed = images.failed,
		problems = problems.takeLast(MAX_PROBLEMS),
	)
	return if (next.left.isEmpty()) report(next) else continuePage(next)
}

/**
 * [text] with each image reference, as the kit's `findImageIds` reads one, naming [copy]'s id for it.
 * When [copy] gives null, a shown image (`![alt](…)`) is dropped whole, and any other reference loses its
 * destination, so nothing points at an unrelated image here.
 */
private fun rewriteImages(text: String, copy: (Int) -> Int?): String {
	var at = text.indexOf(IMAGE_REFERENCE_PREFIX)
	if (at < 0) return text
	val out = StringBuilder()
	var kept = 0
	while (at >= 0) {
		val start = at + IMAGE_REFERENCE_PREFIX.length
		var end = start
		while (end < text.length && text[end] in '0'..'9') end++
		val bounded = (at == 0 || !isReferenceLead(text[at - 1])) && (end == text.length || !isWordChar(text[end]))
		val id = if (end > start && bounded) text.substring(start, end).toIntOrNull() else null
		if (id != null) {
			val copied = copy(id)
			if (copied != null) {
				out.appendRange(text, kept, start).append(copied)
				kept = end
			} else {
				val shown = shownImage(text, at, end, kept)
				out.appendRange(text, kept, shown?.first ?: at)
				kept = shown?.let { it.last + 1 } ?: destinationEnd(text, end)
			}
		}
		at = text.indexOf(IMAGE_REFERENCE_PREFIX, maxOf(end, kept))
	}
	return out.appendRange(text, kept, text.length).toString()
}

/**
 * The `![alt](…)` whose destination is the reference at [at], its id ending at [idEnd], if it starts at or
 * after [from]: brackets in the alt text balanced, and a title, in quotes or parentheses, skipped whole.
 */
private fun shownImage(text: String, at: Int, idEnd: Int, from: Int): IntRange? {
	var i = at - 1
	if (i >= 0 && text[i] == '<') i--
	while (i >= 0 && text[i].isWhitespace()) i--
	if (i < 1 || text[i] != '(' || text[i - 1] != ']') return null
	var depth = 0
	var open = i - 1
	while (open >= from) {
		if (!isEscaped(text, open)) {
			if (text[open] == ']') depth++
			if (text[open] == '[' && --depth == 0) break
		}
		open--
	}
	if (open < from + 1 || text[open - 1] != '!') return null
	var end = destinationEnd(text, idEnd)
	if (end < text.length && text[end] == '>') end++
	while (end < text.length && text[end].isWhitespace()) end++
	if (end < text.length && text[end] in "\"'(") {
		val close = if (text[end] == '(') ')' else text[end]
		end++
		while (end < text.length && (text[end] != close || isEscaped(text, end))) end++
		if (end == text.length) return null
		end++
		while (end < text.length && text[end].isWhitespace()) end++
	}
	return if (end < text.length && text[end] == ')') open - 1..end else null
}

/** Whether the character at [at] follows an odd number of backslashes. */
private fun isEscaped(text: String, at: Int): Boolean {
	var slashes = 0
	while (at - slashes - 1 >= 0 && text[at - slashes - 1] == '\\') slashes++
	return slashes % 2 == 1
}

/** Where a reference's destination ends after its id at [from]: past a `?query`, such as Hammer's size. */
private fun destinationEnd(text: String, from: Int): Int {
	if (from == text.length || text[from] != '?') return from
	var end = from
	while (end < text.length && !text[end].isWhitespace() && text[end] !in ")>\"") end++
	return end
}

private fun isReferenceLead(c: Char) = isWordChar(c) || c == '+' || c == '.' || c == '-'

private fun isWordChar(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

private fun continuePage(run: Run): ActionReply {
	val markdown = "Copied ${run.copied} of ${run.total} entries from **${markdownText(run.selection.from)}** so far. " +
		"Hammer copies a large encyclopedia a part at a time: Continue copies the next part.\n\n" +
		"*Stop ends here. Running it again later copies only what is missing, though images shared with entries copied now are copied again.*"
	return ActionReply(
		Page(
			title = TITLE,
			markdown = markdown,
			buttons = listOf(Button("stop", "Stop", validate = false), Button("continue", "Continue", primary = true)),
			state = stateOf(run),
		),
	)
}

private fun report(run: Run): ActionReply {
	progress(1.0)
	val markdown = buildString {
		append("Copied ${count(run.copied, "entry", "entries")} from **${markdownText(run.selection.from)}**")
		append(if (run.images.isNotEmpty()) ", with ${count(run.images.size, "image", "images")}." else ".")
		if (run.left.isNotEmpty()) append(" Stopped with ${count(run.left.size, "entry", "entries")} left to copy.")
		if (run.problems.isNotEmpty()) {
			append("\n\nSome did not copy in full:\n\n")
			append(run.problems.joinToString("\n") { "- $it" })
		}
	}
	return ActionReply.document(markdown, title = TITLE)
}

/**
 * Copies images from [from] into [to], each once: an image two entries show, or one an entry shows and
 * names in its text, is one image here too. [copies] maps ids there to ids here, and [failed] ids there to
 * why they could not be copied, both from earlier batches.
 */
private class ImageCopier(private val from: String, private val to: String, copies: Map<Int, Int>, failed: Map<Int, String>) {
	val copies = copies.toMutableMap()
	val failed = failed.toMutableMap()

	/** Bytes of images read in this call. */
	var bytes = 0L
		private set

	/** The id here of the image [id] there, copying it if it is not here yet; null, noted in [failures], when it cannot be. */
	fun copy(id: Int, failures: MutableMap<Int, String>): Int? {
		copies[id]?.let { return it }
		failed[id]?.let { failures[id] = it; return null }
		return try {
			add(id).also { copies[id] = it }
		} catch (e: OperationException) {
			val reason = if (e.kind == "NotFound") "deleted" else e.message ?: e.kind
			failed[id] = reason
			failures[id] = reason
			null
		}
	}

	/** Adds the image [id] there to the end of [entry]'s images here, noting a failure in [failures]. */
	fun attach(id: Int, entry: Int, failures: MutableMap<Int, String>) {
		val copy = copy(id, failures) ?: return
		try {
			Hammer.entry.images.add(to, entry, copy)
		} catch (e: OperationException) {
			failures[id] = e.message ?: e.kind
		}
	}

	/**
	 * Adds a copy of the image [id] there, its id here. The bytes pass through as the base64 Hammer sent,
	 * since decoding and encoding them again would spend a large part of the call's fuel on each image.
	 */
	private fun add(id: Int): Int {
		val reply = callJsonText("image.get", buildJsonObject { put("project", from); put("id", id) })
		val content = stringRange(reply, "content") ?: throw OperationException("Failed", "Hammer sent image $id without its content")
		val meta = Json.parseToJsonElement(reply.replaceRange(content, "")).jsonObject
		bytes += (content.last - content.first + 1) / 4 * 3
		val added = callJson(
			"image.add",
			buildJsonObject {
				put("project", to)
				put("name", meta.getValue("name").jsonPrimitive.content)
				put("extension", meta.getValue("extension").jsonPrimitive.content)
				put("content", reply.substring(content))
			},
		)
		return added.jsonObject.getValue("id").jsonPrimitive.int
	}
}

/** Where the string value of [key] lies in [json], between its quotes, for a value with no escapes such as base64. */
private fun stringRange(json: String, key: String): IntRange? {
	var found = json.indexOf("\"$key\"")
	while (found >= 0) {
		var at = found + key.length + 2
		while (at < json.length && json[at].isWhitespace()) at++
		if (at < json.length && json[at] == ':') {
			at++
			while (at < json.length && json[at].isWhitespace()) at++
			if (at == json.length || json[at] != '"') return null
			val end = json.indexOf('"', at + 1)
			return if (end < 0) null else at + 1 until end
		}
		// The key's name as a value, such as an image named "content".
		found = json.indexOf("\"$key\"", found + 1)
	}
	return null
}

private fun count(n: Int, one: String, many: String) = "$n ${if (n == 1) one else many}"

private fun nameList(entries: List<EntrySummary>): String = buildString {
	append(entries.take(MAX_LISTED).joinToString(", ") { markdownText(it.name) })
	if (entries.size > MAX_LISTED) append(", and ${entries.size - MAX_LISTED} more")
}

/** [text] as it should read, with the characters that would format it escaped. */
private fun markdownText(text: String): String = buildString {
	for (c in text) {
		if (c in "\\*_`[]<>#|~=") append('\\')
		append(c)
	}
}

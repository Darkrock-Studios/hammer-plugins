// Import encyclopedia: copies entries from another project into the one it runs in, each with its text, tags,
// aliases, and images, in order with the primary first. Entries whose type and name are already here are
// skipped, so running it again after a stop, or after adding to the old book, copies only what is missing.
import hammer.ActionReply
import hammer.ActionReply.Button
import hammer.ActionReply.Field
import hammer.ActionReply.Page
import hammer.ActionRequest
import hammer.OperationException
import hammer.input
import hammer.ops.EntryKind
import hammer.ops.EntrySummary
import hammer.ops.Hammer
import hammer.progress
import hammer.state
import hammer.stateOf
import kotlinx.serialization.Serializable

/** What to copy: the project to copy from, one entry type or [ALL], and a tag, or blank for any. */
@Serializable
data class Selection(val from: String = "", val type: String = ALL, val tag: String? = null)

/**
 * A copy under way, carried from one call to the next: the entries left, in order, what is done, and the
 * images copied so far, by their id there, so an image shared by entries in different batches is copied once.
 */
@Serializable
data class Run(
	val selection: Selection,
	val total: Int,
	val left: List<Int>,
	val copied: Int = 0,
	val imagesCopied: Int = 0,
	val images: Map<Int, Int> = emptyMap(),
	val problems: List<String> = emptyList(),
)

internal const val ALL = "all"

/** The most names a page lists before saying how many more there are. */
internal const val MAX_LISTED = 40

/** The most problems a report lists; the state carries them between batches. */
internal const val MAX_PROBLEMS = 100

/**
 * How much one call copies before asking to continue. Every image passes through the module as base64 both
 * ways, and a call has a fixed fuel budget, so a large encyclopedia is copied in batches.
 */
internal var batchEntries = 100
internal var batchBytes = 24 shl 20

private val TYPES = listOf(
	EntryKind.Person to "People",
	EntryKind.Place to "Places",
	EntryKind.Thing to "Things",
	EntryKind.Event to "Events",
	EntryKind.Idea to "Ideas",
)

/**
 * A reference to an image in entry text: one shown, `![alt](hammer://image/5)`, its destination perhaps in
 * angle brackets or with a title, whose id is group 2; or any other, such as a link, whose id is group 3.
 */
private val IMAGE_IN_TEXT = Regex("""(!\[[^\]]*]\(\s*<?hammer://image/(\d+)>?(?:\s+"[^"]*")?\s*\))|hammer://image/(\d+)""")

fun copyEncyclopedia(request: ActionRequest): ActionReply = try {
	when (request.button) {
		null -> pickPage(request, Selection())
		"preview" -> preview(request, request.input<Selection>())
		"copy" -> request.state<Selection>()?.let { start(request, it) } ?: pickPage(request, Selection())
		"continue" -> request.state<Run>()?.let { copyBatch(request, it) } ?: pickPage(request, Selection())
		"stop" -> request.state<Run>()?.let { report(it) } ?: pickPage(request, Selection())
		// Back, or a button no page of this version has.
		else -> pickPage(request, request.state<Selection>() ?: Selection())
	}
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
			title = "Import encyclopedia",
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
	val here = Hammer.entry.list(request.project).entries.mapTo(mutableSetOf(), ::key)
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
	val markdown = buildString {
		val from = "**${markdownText(selection.from)}**"
		if (plan.copy.isEmpty()) {
			append("There is nothing in $from to copy")
			append(if (plan.existing.isEmpty() && plan.unknown.isEmpty()) " that matches." else ".")
		} else {
			append("${count(plan.copy.size, "entry", "entries")} to copy from $from:\n\n")
			append(nameList(plan.copy))
		}
		if (plan.existing.isNotEmpty()) {
			append("\n\n${count(plan.existing.size, "entry has", "entries have")} the same name and type as one here, and will be skipped:\n\n")
			append(nameList(plan.existing))
		}
		if (plan.repeated.isNotEmpty()) {
			append("\n\n${count(plan.repeated.size, "entry has", "entries have")} the same name and type as another in $from, and only the first is copied:\n\n")
			append(nameList(plan.repeated))
		}
		if (plan.unknown.isNotEmpty()) {
			append("\n\n${count(plan.unknown.size, "entry is", "entries are")} of a type this plugin does not know, and will be skipped.")
		}
		if (plan.copy.isNotEmpty()) {
			append("\n\n*Each entry keeps its text, tags, aliases, and images. Its scene references and timeline places belong to the old book and are not copied.*")
		}
	}
	val back = Button("back", "Back", validate = false)
	val buttons = if (plan.copy.isEmpty()) listOf(back) else listOf(back, Button("copy", "Copy ${count(plan.copy.size, "entry", "entries")}", primary = true))
	return ActionReply(Page(title = "Import encyclopedia", markdown = markdown, buttons = buttons, state = stateOf(selection)))
}

/** Starts copying what [selection] picks, listing it again so anything added or copied since the preview counts. */
private fun start(request: ActionRequest, selection: Selection): ActionReply {
	val entries = plan(request, selection).copy.map { it.id }
	return copyBatch(request, Run(selection, entries.size, entries))
}

/** Copies the next batch of [run]'s entries, then shows the report, or how far it got with a Continue button. */
private fun copyBatch(request: ActionRequest, run: Run): ActionReply {
	val from = run.selection.from
	val images = ImageCopier(from, request.project, run.images)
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
			images.failures.clear()
			val text = rewriteImages(entry.text, images)
			val created = Hammer.entry.create(request.project, entry.name, entry.type, text, entry.tags, entry.aliases)
			copied++
			for (image in entry.images.orEmpty()) images.attach(image, created.id)
			if (images.failures.isNotEmpty()) {
				val reasons = images.failures.values.distinct().joinToString("; ") { markdownText(it) }
				problems += "**${markdownText(entry.name)}**: ${count(images.failures.size, "image", "images")} could not be copied ($reasons)"
			}
		} catch (e: OperationException) {
			problems += "**${markdownText(name)}**: ${markdownText(e.message ?: "could not be copied")}"
		}
	}
	val next = run.copy(
		left = run.left.drop(done),
		copied = copied,
		imagesCopied = run.imagesCopied + images.copied,
		images = images.copies,
		problems = problems.takeLast(MAX_PROBLEMS),
	)
	return if (next.left.isEmpty()) report(next) else continuePage(next)
}

/**
 * [text] with each image it refers to copied and named by its id here. An image that cannot be copied is
 * dropped: shown images whole, and the destination of any other reference, so nothing points at an
 * unrelated image here.
 */
private fun rewriteImages(text: String, images: ImageCopier): String = IMAGE_IN_TEXT.replace(text) { match ->
	val id = match.groups[2] ?: match.groups[3]!!
	val start = id.range.first - match.range.first
	images.copy(id.value.toInt())?.let { match.value.replaceRange(start, start + id.value.length, it.toString()) } ?: ""
}

private fun continuePage(run: Run): ActionReply {
	val markdown = "Copied ${run.copied} of ${run.total} entries from **${markdownText(run.selection.from)}** so far. " +
		"Hammer copies a large encyclopedia a part at a time: Continue copies the next part.\n\n" +
		"*Stop ends here. Running it again later copies only what is missing, though images shared with entries copied now are copied again.*"
	return ActionReply(
		Page(
			title = "Import encyclopedia",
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
		append(if (run.imagesCopied > 0) ", with ${count(run.imagesCopied, "image", "images")}." else ".")
		if (run.left.isNotEmpty()) append(" Stopped with ${count(run.left.size, "entry", "entries")} left to copy.")
		if (run.problems.isNotEmpty()) {
			append("\n\nSome did not copy in full:\n\n")
			append(run.problems.joinToString("\n") { "- $it" })
		}
	}
	return ActionReply.document(markdown, title = "Import encyclopedia")
}

/**
 * Copies images from [from] into [to], each once: an image two entries show, or one an entry shows and
 * names in its text, is one image here too. [copies] maps ids there to ids here, from earlier batches.
 */
private class ImageCopier(private val from: String, private val to: String, copies: Map<Int, Int>) {
	val copies = copies.toMutableMap()
	var copied = 0
		private set

	/** Bytes of images read in this call. */
	var bytes = 0L
		private set

	/** Why each image of the current entry could not be copied, by its id there. */
	val failures = linkedMapOf<Int, String>()

	private val unreadable = mutableMapOf<Int, String>()

	/** The id here of the image [id] there, copying it if it is not here yet; null when it cannot be copied. */
	fun copy(id: Int): Int? {
		copies[id]?.let { return it }
		unreadable[id]?.let { failures[id] = it; return null }
		return try {
			val image = Hammer.image.get(from, id)
			bytes += image.content.size
			Hammer.image.add(to, image.name, image.extension, image.content).id.also { copies[id] = it; copied++ }
		} catch (e: OperationException) {
			val reason = if (e.kind == "NotFound") "deleted" else e.message ?: e.kind
			unreadable[id] = reason
			failures[id] = reason
			null
		}
	}

	/** Adds the image [id] there to the end of [entry]'s images here, noting a failure in [failures]. */
	fun attach(id: Int, entry: Int) {
		val copy = copy(id) ?: return
		try {
			Hammer.entry.images.add(to, entry, copy)
		} catch (e: OperationException) {
			failures[id] = e.message ?: e.kind
		}
	}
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

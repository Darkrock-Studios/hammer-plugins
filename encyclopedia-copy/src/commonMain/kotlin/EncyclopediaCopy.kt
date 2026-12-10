// Copy encyclopedia: copies entries from another project into the one it runs in, each with its text, tags,
// aliases, and images, in order with the primary first. Entries whose name is already here are skipped, so
// running it again after a stop, or after adding to the old book, copies only what is missing.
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

internal const val ALL = "all"

/** The most names a page lists before saying how many more there are. */
internal const val MAX_LISTED = 40

private val TYPES = listOf(
	EntryKind.Person to "People",
	EntryKind.Place to "Places",
	EntryKind.Thing to "Things",
	EntryKind.Event to "Events",
	EntryKind.Idea to "Ideas",
)

/** An image in entry text: `![alt](hammer://image/5)`, the destination sometimes in angle brackets. */
private val IMAGE_IN_TEXT = Regex("""!\[[^\]]*]\(<?hammer://image/(\d+)>?\)""")

fun copyEncyclopedia(request: ActionRequest): ActionReply = try {
	when (request.button) {
		null -> pickPage(request, Selection())
		"preview" -> preview(request, request.input<Selection>())
		"copy" -> request.state<Selection>()?.let { copy(request, it) } ?: pickPage(request, Selection())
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
				"Entries with a name already here are skipped.",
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

/** What [selection] would copy: the entries to add, and those skipped because their name is here already. */
private class Plan(val copy: List<EntrySummary>, val existing: List<EntrySummary>, val unknown: List<EntrySummary>)

private fun plan(request: ActionRequest, selection: Selection): Plan {
	val type = TYPES.firstOrNull { it.first.value == selection.type }?.first
	val tag = selection.tag.orEmpty().trim().removePrefix("#").ifBlank { null }
	val source = Hammer.entry.list(selection.from, type, tag).entries
	val here = Hammer.entry.list(request.project).entries.mapTo(mutableSetOf()) { nameKey(it.name) }
	val (known, unknown) = source.partition { it.type != EntryKind.Unknown }
	val (existing, copy) = known.partition { nameKey(it.name) in here }
	return Plan(copy, existing, unknown)
}

private fun nameKey(name: String) = name.trim().lowercase()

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
			append("\n\n${count(plan.existing.size, "entry is", "entries are")} here already, by name, and will be skipped:\n\n")
			append(nameList(plan.existing))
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

/** Copies what [selection] picks, listing it again so anything added or copied since the preview counts. */
private fun copy(request: ActionRequest, selection: Selection): ActionReply {
	val entries = plan(request, selection).copy
	val images = ImageCopier(selection.from, request.project)
	var copied = 0
	val problems = mutableListOf<String>()
	entries.forEachIndexed { i, summary ->
		progress(i.toDouble() / entries.size, "Copying ${summary.name}")
		try {
			val entry = Hammer.entry.read(selection.from, summary.id)
			val missing = mutableListOf<Int>()
			val text = IMAGE_IN_TEXT.replace(entry.text) { match ->
				val id = match.groupValues[1].toInt()
				val digits = match.groups[1]!!.range
				images.copy(id)?.let { match.value.replaceRange(digits.first - match.range.first, digits.last - match.range.first + 1, it.toString()) }
					?: "".also { missing += id }
			}
			val created = Hammer.entry.create(request.project, entry.name, entry.type, text, entry.tags, entry.aliases)
			copied++
			for (id in entry.images.orEmpty()) {
				if (!images.attach(id, created.id)) missing += id
			}
			if (missing.isNotEmpty()) problems += "**${markdownText(entry.name)}**: ${count(missing.distinct().size, "image", "images")} could not be copied"
		} catch (e: OperationException) {
			problems += "**${markdownText(summary.name)}**: ${markdownText(e.message ?: "could not be copied")}"
		}
	}
	progress(1.0)
	val markdown = buildString {
		append("Copied ${count(copied, "entry", "entries")} from **${markdownText(selection.from)}**")
		append(if (images.copied > 0) ", with ${count(images.copied, "image", "images")}." else ".")
		if (problems.isNotEmpty()) {
			append("\n\nSome did not copy in full:\n\n")
			append(problems.joinToString("\n") { "- $it" })
		}
	}
	return ActionReply.document(markdown, title = "Import encyclopedia")
}

/**
 * Copies images from [from] into [to], each once: an image two entries show, or one an entry shows and
 * names in its text, is one image here too.
 */
private class ImageCopier(private val from: String, private val to: String) {
	private val copies = mutableMapOf<Int, Int>()
	var copied = 0
		private set

	/** The id here of the image [id] there, copying it if it is not here yet; null when it cannot be read. */
	fun copy(id: Int): Int? = copies[id] ?: read(id)?.let { image ->
		Hammer.image.add(to, image.name, image.extension, image.content).id.also { copies[id] = it; copied++ }
	}

	/** Adds the image [id] there to the end of [entry]'s images here; false when it cannot be read. */
	fun attach(id: Int, entry: Int): Boolean {
		val copy = copy(id) ?: return false
		Hammer.entry.images.add(to, entry, copy)
		return true
	}

	// An id can name an image deleted since.
	private fun read(id: Int) = try {
		Hammer.image.get(from, id)
	} catch (e: OperationException) {
		if (e.kind == "NotFound") null else throw e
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

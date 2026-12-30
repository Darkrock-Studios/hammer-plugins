# Character interview

Interviews a character a page of questions at a time, then writes the answers into a new
encyclopedia entry for them, or adds them to one they already have.

## Using it

Interview a character, on Project Home, asks whether the answers go to a new entry or an existing one,
who the character is, by a name for a new entry or by picking an existing one from the encyclopedia's
people, and for an interview:

- **Quick:** 12 questions.
- **Full:** 33 questions.
- **Proust questionnaire:** the 31 questions of the confession album Marcel Proust filled in around
  1890, in the plugin's own English wording.

It then puts the questions a page at a time, each answered in a plain multiline field, with Back and
Next, and ends on a review of what it is about to write: a heading for each page answered, and each
question in bold over its answer. Questions left blank are left out.

- **A new entry:** Create entry adds a person entry and opens it. With nothing answered, it has the name
  alone.
- **An existing entry:** Add to entry puts the answers after the text the entry already has, and opens
  it. Its name, tags, and aliases stay as they are. With nothing answered, there is nothing to add.

A run closed part way is kept, and picks up where you left it. Switching interviews, or where the
answers go, keeps the answers.

## Development

Written in Kotlin. It asks for `entry.create`, and for `entry.read` and `entry.update` to add to an
existing entry.

- **First page:** where the answers go has `on_change`, so picking an existing entry swaps the name for
  the picker. Before Hammer 4.1, which ignores `on_change`, the name or picker the page lacks is on a page
  after it. The first page is the manifest's because Hammer keeps no run when that page is closed
  untouched, but would keep one for a page the plugin replied with. Its name and picker are not
  `required`, since Hammer would insist on the one showing whatever was picked; the plugin checks them.
- **Picking an entry:** an `entity` field with `kinds = ["entry"]` and `entry_types = ["person"]`.
- **Adding to an entry:** `entry.update` replaces the whole text, so the entry is read again just before
  it. A code fence the entry leaves open is closed first. An edit of the entry left open in Hammer does
  not pick up the answers, and saving it overwrites them.
- **Pages:** a page per heading of the interview, titled like "Mara: Wants and fears (2 of 4)". Back
  has `validate = false`, so it never stops on a field.
- **State:** every page's `state` is the whole run (the name or the entry picked, the interview, the
  page, and every answer by interview and question), so each call starts from the request alone. The
  manifest has `keep = true`, so Hammer keeps a run the user leaves. A `state` the plugin cannot read
  starts again on the first page, keeping what it can.
- **Text fields:** each question is a `plain` multiline field, since a rich editor per question
  repeats its format bar down the page.
- **Errors:** a name Hammer would refuse for an entry, no entry picked, and a failed operation reply
  with `errors`.
- **Open:** Create entry and Add to entry reply with `open` for the entry, which ends the run.
- **Answers** go into the entry as typed, except that their headings move down until the highest is
  `###`, so an answer cannot start a section of the entry, and a code fence left open is closed.
- **Code fences** are read as Hammer's editor reads them (`walkFences` in ComposeTextEditor), which
  differs from CommonMark: a fence belongs to a list item only when it opens on the item's first line.
- **Interviews** are markdown files in `resources/sets/<id>.md`: a `## Heading` per page, an optional
  paragraph under it as the page's intro, and a `- ` bullet per question. Adding one is a file there
  and an entry in `SETS` in `CharacterInterview.kt`.

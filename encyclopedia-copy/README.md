# Copy encyclopedia

Copies encyclopedia entries from another project into this one, such as from a first book into its
sequel, each with its text, tags, aliases, and images.

## Using it

Import encyclopedia, on Project Home, asks which project to copy from, and
optionally one type of entry and a tag. Next lists what it will copy, and the entries it will skip:
those whose name is here already (in any case), and those of a type it does not know. Copy copies
them, with progress and a Stop button, then reports how many entries and images it copied and
anything that did not copy in full.

Since entries already here by name are skipped, running it again after a stop, or after adding to the
old book, copies only what is missing. Scene references and timeline places belong to the old book
and are not copied.

## Development

Written in Kotlin. It asks for `project.list`, `entry.list`, `entry.read`, `image.get`,
`entry.create`, `entry.images.add`, and `image.add`: reading and adding, never changing or deleting.

- **Projects:** operations take a project's name, so it reads the other project directly. The first
  page is a reply rather than the manifest's fields, so its `choice` of projects comes from
  `project.list`, leaving out the one it runs in.
- **Pages:** the picks travel in the preview's `state`. Copy lists both projects again rather than
  trusting the preview, so an entry added or copied in between is not copied twice. Back shows the
  picks as they were.
- **Images:** each image is read with `image.get` and added under its own name with `image.add`,
  once however many entries show it or name it in their text; `entry.images.add` then gives each
  entry its images in their order, primary first. Images in an entry's text are written with their
  new ids. An image since deleted is left out, from the text too, and reported.
- **Errors:** an entry that fails to copy is reported and the rest carry on.

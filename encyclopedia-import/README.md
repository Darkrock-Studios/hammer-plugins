# Encyclopedia Import

Copies encyclopedia entries from another project into this one, such as from a first book into its
sequel, each with its text, tags, aliases, and images. Needs Hammer 4.1 or later.

## Using it

Encyclopedia Import, on Project Home, asks which project to copy from, and
optionally one type of entry and a tag. Next lists what it will copy, and the entries it will skip:
those with the same name (in any case) and type as one here, all but the first of those repeated in the
old book, and those of a type it does not know. Copy copies them, with progress, then reports how many
entries and images it copied and anything that did not copy in full. A large encyclopedia is copied a
part at a time, with Continue for the next part and Stop to end there; closing the dialog keeps the run.

Since entries already here are skipped, running it again after a stop, or after adding to the old
book, copies only what is missing. Scene references and timeline places belong to the old book
and are not copied.

## Development

Written in Kotlin. It asks for `ops.list`, `project.list`, `entry.list`, `entry.read`, `image.list`,
`image.bytes`, `entry.create`, `entry.images.add`, and `image.add.bytes`: reading and adding, never
changing or deleting.

- **Projects:** operations take a project's name, so it reads the other project directly. The first
  page is a reply rather than the manifest's fields, so its `choice` of projects comes from
  `project.list`, leaving out the one it runs in.
- **Pages:** the picks travel in the preview's `state`. Copy lists both projects again rather than
  trusting the preview, so an entry added or copied in between is not copied twice. Back shows the
  picks as they were.
- **Batches:** a call has a fixed fuel budget, and what the module allocates is freed only when the
  call returns, so one call copies at most 100 entries, and starts no more once it has read 24 MiB of
  images. The run's `state` carries the entries left and the images copied, or that could not be, so
  each image is fetched once in the run. The manifest sets `keep`.
- **Hammer 4.1:** `image.bytes` and `image.add.bytes` carry raw bytes, which older Hammer lacks, so each
  call checks `ops.list` for them and says so when they are missing.
- **Images:** each image is read with `image.bytes` and added with `image.add.bytes`, under the name
  and extension `image.list` gives for it, once however many entries show it or name it in their text;
  `entry.images.add` then gives each entry its images in their order, primary first. Images in an
  entry's text are written with their new ids, found as the kit's `findImageIds` finds them, whether
  shown, sized, or linked. An image that cannot be copied, deleted or refused, is left out, from the
  text too (a shown one whole, a link's destination only), and reported with the reason; the entry is
  still copied with the rest.
- **Errors:** an entry that fails to copy is reported and the rest carry on.

# Real-world names

Suggests real names from a culture and a decade of birth, picked as often as they were common then,
and adds the ones you pick to the encyclopedia as people.

## Using it

Generate real-world names, on Project Home or an encyclopedia entry, asks for:

- **Culture:** one of 42, from American to Ukrainian.
- **Born in:** any time, or a decade from the 1880s to the 2020s.
- **Given names:** any, feminine, or masculine.
- **Names:** common (only from the most common names, which half the people have between them), a
  realistic mix (the default, each name as often as it is common), or rare (any of the rest, each as
  often as another).
- **How many:** 1 to 20, 8 by default.
- **With surnames:** on by default.

Hammer keeps these for the next run while the project is open. The page lists the names with a button
for each; pressing one adds it to the encyclopedia as a person, and the list comes back with that name
marked as added. The options are under the list: changing any but How many makes a new list, and More
names makes another, taking a new How many. Before Hammer 4.1, More names is what takes every change.

A decade uses the culture's list for the nearest decade within 30 years that has one, and its list of
all years otherwise. Names are written in the culture's order: Chinese, Hungarian, Japanese, and
Korean surname first, and Spanish and Mexican with two surnames.

## Development

Written in Kotlin. It asks for `entry.create` and nothing else. The page works as the other name
generators' do: an inline button per name, the page's `state` holding the list's seed, options, and
which names were added, the manifest's fields again under the list, and a page-level error when the encyclopedia refuses a name.

Each culture is a file, `resources/names/<culture>.txt`, of lists, each a line `[<list>]` and then a
name and how many people have it on each line, a tab between them, most common first: `feminine` and
`masculine`, optionally `feminine-<decade>` and `masculine-<decade>` for those born in a decade, such
as `feminine-1950`, and optionally `surnames`, or `surnames-feminine` and `surnames-masculine` where
they differ. A full name is `{given} {surname}` unless a `format` list's line says otherwise, such as
`{surname} {given}`. Adding a culture is a file and an option in the manifest's `culture` field and
in `CULTURES`.

`tools/` builds the lists, a script for each culture with published statistics (American, Argentine,
Australian, Austrian, Belgian, Brazilian, Canadian and Québécois, Chinese, Czech, English, Finnish,
French, German, Irish, Israeli and Levantine, Italian, Korean, Mexican, New Zealander, Norwegian,
Polish, Scottish, Slovenian, Spanish, Swedish, Swiss) and `wikidata.py` for the rest, from the people
Wikidata has born since 1880. Each replaces the lists it builds in the culture's file and keeps the
others. `resources/names/NOTICE.txt` gives each list's source and terms; the Chinese lists are for
non-commercial use only.

# Keymap Editor

Edit Code on the Go's keyboard shortcuts on a Preferences screen instead of in
`keybindings.json`.

- Lists every command and action with its shortcuts, marked *default* or *yours*, with search.
- Records a shortcut when you press it, or takes typed notation such as `ctrl+shift+e`.
- Sets where a shortcut works and whether it fires in text fields, and fills in command arguments.
- Warns when another shortcut uses the same key in the same place.
- Removes or resets any shortcut. Changes apply at once.

Open it from **Preferences > Keyboard shortcuts**. Long-press the title, a shortcut, or
**Record** for help; the full guide is `src/main/assets/docs/index.html`.

## Requirements

- The Code on the Go release that ships `IdeKeymapService` (ADFA-7596).
- Permission `keymap.write`, to save. Reading the keymap needs none.

## How it works

The IDE owns the keymap. The plugin reads the bindable targets, the defaults and the user's
entries through `IdeKeymapService`, and saves by handing the IDE the complete new list of the
user's entries. The IDE validates every entry, writes the file atomically and reloads the live
keymap; if any entry is invalid nothing is written and the dialog shows why. Before saving, the
plugin re-reads the file and saves nothing if it no longer matches what the screen loaded. The API
has no compare-and-write, so an edit landing between that check and the write is still lost. It
also refuses to save while the IDE rejects the file as a whole, because that would erase entries
nobody could read. The screen reloads the file each time it resumes.

`model/KeymapModel.kt` mirrors the IDE's rule that a removal hides only a default with the same
key and command, and turns each edit into that new list. `model/ArgumentEdit.kt` decides which
command arguments an edit keeps, and `model/KeymapSave.kt` when a save may write. All have unit tests:

```bash
../../gradlew testDebugUnitTest
```

## Build

```bash
../../gradlew assemblePlugin
```

The `.cgp` is written to `build/plugin/`.

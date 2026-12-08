# GTK package dependencies

This map covers references between Sencentra GTK packages in compiled production classes, including nested classes. It compares the clean Java 25 build at baseline `d65b023` with the refactored Java tree at `e3e0932`. The table lists direct dependencies. Package names are relative to `io.github.q7nm.sencentra.gui`, with `gui` denoting that package itself.

| Package | Before | After |
| --- | --- | --- |
| gui | chat, settings, startup, widgets | — |
| chat | gui, dialogs, notifications, widgets | gui, dialogs, notifications, settings, widgets |
| dialogs | gui, settings, settings.widgets, widgets | gui, widgets |
| notifications | widgets | widgets |
| settings | dialogs, settings.pages, settings.widgets, widgets | dialogs, settings.pages, settings.widgets, widgets |
| settings.pages | dialogs, settings, settings.widgets, widgets | gui, dialogs, settings.widgets, widgets |
| settings.widgets | dialogs, widgets | dialogs, widgets |
| startup | gui, widgets | gui, chat, widgets |
| widgets | gui | — |

The nine packages originally formed one strongly connected component with 26 direct edges. The final graph has 21 edges and no strongly connected component spanning multiple packages.

## Ownership of the former cycles

| Original dependency | Owner after the refactor |
| --- | --- |
| `GtkApplication` creates `GtkMainWindow` and `GtkRestoreWindow`. The chat and restore windows referred back to `GtkApplication.Session` and `GtkApplication.Restore`. | `GtkApplication` lives in `startup` alongside `GtkRestoreWindow`. The session record lives with its consumer, `GtkMainWindow`. |
| `ApplicationIcon` read the application ID from the launcher. | The existing icon class holds the ID shared by icon lookup and launcher startup. |
| `GtkPanels` constructed `GtkSettings` and reached into `settings.widgets.SettingsLayout`. Settings and its forms use `GtkPanels.Panel` for dialog lifecycle and background work. | `GtkMainWindow` opens settings through the existing menu callback. `GtkPanels` owns the native dialog and keeps `SettingsLayout` package-private in `dialogs`. Settings can still use the panel directly. |
| `GtkSettings` creates `AppearanceSettingsPage`, which called back into the settings package to apply the theme. | `ThemeStyle` is shared by startup and the appearance page in the leaf `gui` package alongside `GuiWorkers` and `AttachmentSize`. |

There is no new view interface. The application window still owns the menu action, its GTK-thread callback and the active dialog guard. The native settings breakpoint, navigation signals, theme updates and close handlers retain their existing code. `GuiWorkers` still separates blocking work from the GTK main context. Notification rendering still uses avatar widgets, and chat and settings still depend on the widgets they compose.

The five CSS providers continue to supply the existing chat, sidebar, startup, settings and discovery styling. The change moves the settings provider alongside its dialog without editing any rules. Native palette and transitions still come from GTK and Libadwaita.

To reproduce the graph, build each revision with Maven `clean test-compile` and inspect class dependencies with `jdeps --multi-release 25 --ignore-missing-deps -verbose:class -filter:none target/classes`. Filter both ends to the GTK package prefix, drop edges within the same package and compute the strongly connected components.

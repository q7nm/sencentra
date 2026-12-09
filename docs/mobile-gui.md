# Adaptive GTK on Linux

## Baseline audit

The source reviewed is `61a1f7c`. Sencentra runs on Java 25 with Java-GI GTK/Adw 1.0.0-RC3. Its runtime floor is GTK 4.14 and Libadwaita 1.5. The existing Linux desktop metadata and Java launcher make compatible Linux phones and tablets the initial target. A deployment needs a Java 25 runtime for the device architecture, the native libraries and a compositor that exposes an input method and resizes the window around its keyboard. Android, iOS and mobile distribution packaging are outside this Linux adaptation.

| Surface | Existing behavior and mobile blocker |
| --- | --- |
| Unlock, profile creation, restore | The startup form uses a 440-pixel default window and a vertically stacked form. Restore uses its own modal and can exceed short viewports. |
| Chats, contacts, archived chats, global search | A persistent sidebar with a 244-pixel minimum sits alongside the conversation in a `Gtk.Paned`. Narrow windows need access to the same sidebar as a separate page. |
| Conversation, search, typing and composer | The window already owns drafts, history snapshots and local search. The composer uses a bounded GTK text view. Automatic focus can summon a virtual keyboard when opening a chat, and resizing needs to retain history position. |
| Messages and transfers | Bubbles, quotes, image cards and the progress UI already share the same history view. Right-click and the keyboard menu reach actions that should also be available on touch. The image preview minimum and smaller icon buttons need review. |
| Settings, profile and contact details | Settings already uses an adaptive `Adw.Dialog` and `Adw.NavigationSplitView`, with 480-pixel width requests. Several standalone windows request desktop dimensions. |
| Attachment confirmation and file pickers | The confirmation already uses an adaptive dialog and a scrollable form. The image preview has a fixed size request. File selection is delegated to GTK. |
| Lifecycle and accessibility | GTK owns input methods, focus, animations and accessibility. `GuiWorkers` owns blocking work. The app has no mobile suspend or compositor inset API. Wayland behavior needs device-level verification. |

## Adaptation design

Keep the existing widgets, renderer, drafts and desktop divider. At one width breakpoint move the existing sidebar and chat into a collapsed native navigation view and expose a back button. Reuse the same settings pages, GTK dialogs and history restoration. Keep focus in the sidebar when returning from a phone chat. Adapt the composer and menus only where touch and the keyboard need distinct behavior.

The first pass should touch approximately six to ten UI files. Expect roughly 100–180 additional Java lines and no new libraries or parallel screens. Use native scrolling and the GTK text input method. Verify physical gestures, keyboard insets and suspend/resume separately whenever a Linux mobile compositor or device is available.

## Implemented behavior

The source revision is `b049bcc349f8cd75d850c43671ce61a9ff09f540`. The breakpoint uses a width of 720sp. The desktop pane and its divider stay available above it. Below it a collapsed Adwaita navigation split shows the sidebar or the selected conversation. Back, Escape and the native navigation page share the same selection and draft state. The compact composer uses Enter for a new line and sends through the existing Send action. Opening a conversation with a mouse or keyboard focuses the editor at either window width. Touch navigation leaves focus available for an explicit tap in the editor. The chat continues following the bottom during viewport changes when the user is already following it.

Compact messages have a visible actions button, while text selection and the desktop menu shortcuts remain available. The popover has a bounded scroll area. Image cards reduce their minimum width and the mobile image viewer and forward picker share the existing dialog lifecycle. Settings opens its category list on phones and keeps the existing pages, native transitions and theme logic. Unlock and restore use scrollable forms and a narrower preferred field size. GTK and the compositor remain responsible for the actual input method, virtual keyboard and system insets.

### Files

| Area | Java files |
| --- | --- |
| Window and startup | `GtkMainWindow`, `GtkApplication`, `GtkRestoreWindow` |
| Chat presentation | `ChatHistory`, `ChatStyle`, `MessageBubble`, `MessageMenu` |
| Files | `AttachmentDialog`, `AttachmentWidgets`, `ImageViewer`, `ForwardDialog` |
| Settings and dialogs | `GtkPanels`, `SettingsLayout` |

The implementation changes 13 Java files (+238/−55) and adds no classes, interfaces or dependencies. The three documentation files are `architecture.md`, `mobile-gui.md` and `validation.md`.

## Local verification

| Scenario | Observed result |
| --- | --- |
| Phone at 360×640 and 320×568 | The 360px unlock flow succeeded. The post-unlock chat and settings fit at 320px. The photo card, bottom-sheet image viewer and touch-action menu remained usable at 320px. The unlock window itself retained a 360px minimum on the tested X11 setup. |
| Keyboard space and draft | Reducing the viewport from 360×640 to 360×420 kept the editor and latest message visible. Both lines of a draft survived Back, reopening the chat and resizing. Enter inserted a new line in compact mode. |
| Orientation and tablet | At 640×360 the chat stayed in one column. At 800×640 both panels were visible with the same conversation and draft. |
| Desktop at 1080×720 | Comparing the baseline and adapted text chat screenshots showed differences confined to the editor caret. The wide view still uses the original GTK pane. |
| Native style and motion | Tested on GTK 4.18 and Libadwaita 1.7 under Linux X11/Xvfb with synthetic profiles. Appearance switched to Dark at 320px with the Libadwaita high-contrast override active. Focus and selected controls remained visible. A 30 fps capture contains intermediate frames in the native page slide. Rendering performance on physical devices was outside this test. |
| Build and static checks | Offline Maven compilation, HistoryLayoutCheck (74 assertions), MessageTextCheck, NotificationCheck, ShutdownWaitCheck and native PackageCheck passed. Eclipse JDT with Java 25 and JSpecify reported zero diagnostics across 348 files. The formatter and `git diff --check` passed. `jdeps` retained the same 21 direct GTK package edges and no package cycle. |

The initial deployment target remains compatible Linux devices with Java 25, GTK 4.14+ and Libadwaita 1.5+. Xvfb exercised native widgets and viewport sizes. Real touch swipes, a Wayland virtual keyboard and IME, safe-area insets, suspension, battery use and animation smoothness on a physical screen require device validation. Full backup restoration, export and every settings page were outside the focused native smoke run.

## Density and startup follow-up

The startup form now opens at 440×460 for an existing profile and reserves more height for profile creation. The main window returns to 1080×720 after unlocking at the ordinary startup width. A window narrowed below 420 GTK logical pixels retains its size.

Chat messages, action menus, the composer and conversation rows use tighter spacing. Narrow windows still use the same one-column navigation and keep the visible message actions button.

On Linux X11/Xvfb the unlock form showed every action without a scrollbar. Unlock opened a 1080×720 main window. The chat and actions menu were checked at 550×720 and the chat at 360×640 in the dark theme. Maven offline compilation, HistoryLayoutCheck, MessageTextCheck and ShutdownWaitCheck passed. Eclipse JDT with Java 25 and JSpecify reported zero diagnostics across 348 files.

## Compact-window keyboard focus

At 550×720 on Linux/Xvfb, typing went directly into the composer after opening a chat with the mouse, returning to the list and reopening it, and activating the chat with Tab and Enter. Returning to the chat preserved the draft. The touchscreen and virtual keyboard paths still require a physical device check.

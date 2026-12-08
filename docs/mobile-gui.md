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

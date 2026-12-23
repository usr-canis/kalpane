# ಕಲ್ಪನೆ · Kalpane

Kalpane is for people who think with both a keyboard and a pen: each page holds Markdown text and stylus drawing together, stored as plain files you own.

Status: rewrite in progress. The previous version is kept on the `pre-rewrite` branch.

## Using it

The app opens on your notebooks. A notebook holds pages, and each page combines Markdown text with a drawing layer.

- **Text:** tap with a finger to type. Markdown renders as you type; raw syntax shows only on the line you are editing. Headings, emphasis, links, lists, checklists (tap to tick), quotes, rules and fenced code blocks with basic syntax colouring.
- **Drawing:** the stylus draws anywhere on the page: pen, highlighter, eraser (whole or partial strokes). Fingers type and scroll unless *Draw with finger* is on in Settings.
- **Handwriting:** lasso strokes and choose *To text* to convert handwriting (English or Kannada) with on-device ML Kit; hold the pen still at the end of a stroke to snap it into a clean shape.
- **Shapes:** line, arrow, rectangle, ellipse. Select one to move, resize or rotate it.
- **Images:** insert from the photo picker, then move, resize, rotate, bring forward, send backward or delete.
- **Select:** lasso strokes, shapes and images to move, scale, rotate, reorder or delete them together.
- Undo and redo cover text and drawing. Pinch to zoom.
- **Search** every page from the home screen; **Recent** jumps back to the latest pages.
- **Export** a page as PDF or PNG, or a notebook as one PDF, through the share sheet.
- **Links:** `[[Page]]` or `[[Notebook/Page]]` links to another page (tap to open, or create it); each page lists its **backlinks**.
- **Tags:** `#tag` anywhere in text; tap a tag or pick one on the home screen to see every page with it. Notebooks can be pinned to the top.
- **Templates:** new pages start from built-in templates (meeting, journal, checklist, lecture, code, sketch) or your own: *Save as template* puts a page in the `Templates` notebook, which is versioned like any other.
- **Trash:** deleted pages and notebooks can be restored for 30 days. *Discard changes*, and restoring an old version from the page list, also put the version they replace there.
- Long-press a notebook or page, or tap its ⋮ button, for its actions.
- The pen draws through AndroidX Ink's low-latency overlay while the stylus is down.

## How pages are stored

```
<notebook>/notebook.json          page order
<notebook>/<page>.md              text
<notebook>/<page>.canvas.json     strokes, shapes, image placement
<notebook>/assets/<sha256>.<ext>  images
```

Pages use a fixed 800-unit width, so drawings stay aligned with text on every screen. The same layout is used in your private notes repository.

Notes live only on this device until you add a remote: Android backup is switched off for the app, so uninstalling it or losing the phone loses anything you have not pushed or exported.

## Remote (GitHub)

1. Create a **private** repository with a README.
2. Create a [fine-grained token](https://github.com/settings/personal-access-tokens/new) for only that repository, with **Contents: read and write**.
3. In Settings → Remote → **Add remote**, enter `owner/repository`, the branch and the token.
4. Use **Pull** and **Push** in the Git bar, or on any notebook or page.

Push pulls the same scope first, then commits and pushes it to origin. Notebooks are folders at the top of the repository; files outside notebook folders (such as the README) are left alone. If a page changed both here and on GitHub, your version is kept and GitHub's version is saved alongside it as “(conflict)”. This also holds for a page that is open while you pull: without edits of your own it updates in place. The branch is never force-pushed. **View changes** shows a page's diff against origin, like `git diff`; **History** opens any commit of a page and can restore it. *Auto push* pulls and pushes every 6 hours on Wi-Fi, and waits while a page is open. The token is encrypted with the Android Keystore and never leaves the device except in requests to api.github.com.

## Build

JDK 17 and Android SDK 36:

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug
```

The unit tests cover storage, trash, saving while a pull changes the page, and sync against a fake GitHub server. CI also runs a walkthrough on phone and tablet emulators.

CI builds the debug APK on every push to `main` and uploads it as a workflow artifact. Preview releases are published by running the **Publish preview APK** workflow with a version number; it creates the `preview-v<version>` tag and a GitHub prerelease.

## License

GPL-3.0-or-later for the application. See [LICENSE](LICENSE) and [NOTICE.md](NOTICE.md) for the Mallige font and supplied artwork attribution.

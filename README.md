# TT Triage

A small Android app for quickly triaging unread articles in a [Tiny Tiny RSS](https://tt-rss.org) instance,
one card at a time:

| Gesture | Effect in tt-rss |
|---|---|
| Swipe **right** (or the ★ button) | **Star** the article for reading later on the desktop, and mark it read |
| Swipe **left** (or the ✓ button) | **Mark as read** |
| Swipe **up** (or the ↗ button) | **Open** the article in the browser (and mark read — can be turned off in Settings) |
| Tap the card | Show the full text of the feed item |
| Undo (toolbar or snackbar) | Reverts the last decision, on the server too |

Every dismissed card sends a read update to tt-rss, even when the cached card already looks read.
A right swipe also sets the star. Undo restores the previous read state and, for a right swipe,
the previous star state. Opening with “also mark read” disabled keeps the card in place.

Swipes sync in the background. The app saves pending changes on the device for each server and
username and shows a pending count until tt-rss confirms them. Android retries when connected.
Reopening the app or reloading also retries pending changes for the current account.

The pile can be narrowed to a category or a single feed from the title dropdown; "Fresh articles" maps to
tt-rss' virtual Fresh feed. The chosen source is remembered.

Tap the **Starred** tab beside **Triage** to browse saved articles from tt-rss, including read items.
Tap a row to read the full feed text or **Open original article** to visit the publisher.
Choose **Remove** and confirm to unstar the article on all devices without changing its read status.
Switching back to **Triage** keeps your current card and Undo history.

Tap **Unsubscribe** above a card and confirm the feed name to unsubscribe in tt-rss on all devices.
This action has no Undo. If you were viewing just that feed, the app switches to All articles.

## Build

### Option A – GitHub Actions (no local setup)

Push this folder to a GitHub repository. The included workflow (`.github/workflows/build.yml`) builds a debug
APK on every push. Download it either from the workflow run's **Artifacts** section or, for pushes to the
default branch, from the rolling **"Latest debug build"** pre-release on the Releases page. Install it on your
phone (allow installs from unknown sources).

### Option B – Android Studio

Open the folder in Android Studio (Ladybug or newer), let it sync, then **Run**. Or on the command line with an
Android SDK installed:

```sh
./gradlew assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk
```

Toolchain: Kotlin 2.0, AGP 8.7, Jetpack Compose (Material 3), min SDK 26 (Android 8.0), target SDK 35.

## tt-rss setup

1. In tt-rss: *Preferences → General → Enable API* (per user).
2. In the app: enter the base URL of your installation (e.g. `https://rss.example.org/tt-rss/`), username and
   password. If your server uses a self-signed certificate, turn on *Trust self-signed certificate*.

The app uses the standard JSON API (`/api/`): `login`, `getCategories`, `getFeeds`, `getHeadlines`
(`view_mode=unread` or `all_articles` for Starred), `unsubscribeFeed` and `updateArticle` (field 0 = starred, field 2 = unread). Expired sessions are renewed
automatically. Credentials are kept in app-private storage.

## Project layout

```
app/src/main/java/app/ttriage/
├── MainActivity.kt              Compose entry point, snackbar/undo and URL opening
├── data/
│   ├── Models.kt                Article, Source (All / Fresh / Starred / Category / Feed), settings
│   ├── ArticleSync.kt          Persistent swipe queue and background retries
│   ├── TtRssApi.kt              tt-rss JSON API client (OkHttp + kotlinx.serialization)
│   └── PrefsRepository.kt       DataStore-backed preferences
├── ui/
│   ├── AppViewModel.kt          Queue, paging, decisions, undo, serialized server writes
│   ├── TriageScreen.kt          Card pile screen with action buttons and status line
│   ├── StarredScreen.kt         Starred article list, reader and removal
│   ├── SwipeCard.kt             Swipe gesture handling, card stack and card rendering
│   ├── FeedPicker.kt            Bottom sheet to pick category/feed
│   ├── SettingsScreen.kt        Server + behaviour settings
│   └── Theme.kt                 Material 3 theme (dynamic colour on Android 12+)
└── util/Html.kt                 HTML → plain text
```

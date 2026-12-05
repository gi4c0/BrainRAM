# BrainRAM for Android

Kotlin + Jetpack Compose client for the BrainRAM sync server (`../backend`). The
local Room database is the UI's only data source; every write also queues an
outbox op that syncs when signed in.

## Build

Needs JDK 17+ and an Android SDK with platform 37 (`local.properties` → `sdk.dir`).

```sh
./gradlew :app:assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest    # unit tests
```

`WireContractTest` round-trips rows through a real server and is skipped unless
`BRAINRAM_TEST_SERVER` is set (registration must be open):

```sh
BRAINRAM_TEST_SERVER=http://127.0.0.1:8080 ./gradlew :app:testDebugUnitTest
```

From the emulator the host's server is `http://10.0.2.2:8080` (cleartext is allowed
only for `10.0.2.2` and `localhost`; real servers need HTTPS).

## What's in it

- Capture: composer with `#group` filing (first tag wins, groups created on
  demand, case-insensitive) and `#` autocomplete; photos, camera and files.
- Share target: text, links, images and files (single and multiple) land in the
  Inbox with no UI. Hashtags in shared text are kept as text.
- Views: All and Inbox (newest first), Group (manual order, long-press drag),
  Groups (counts, rename, delete → items to Inbox), Done archive with restore.
- Cards: group chip, link site/type/reading time, priority, sub-item progress,
  image thumbnail. Double-tap marks done with a 5 s undo. Swipe left marks done
  (restores in the Done archive), swipe right opens a move-to-group sheet; both
  undo from the toast. Done, move and delete are also TalkBack custom actions.
- Detail: text, link, attachments, group, priority, reminders, description,
  checklist.
- Reminders: presets (later today, this evening, tomorrow morning, this weekend,
  next week) or a picked date and time. They fire on the device, offline too:
  one AlarmManager alarm sits on the next one due for the signed-in user (the
  assignee, else the creator) and posts a notification with Done, In 1 hour and
  Tomorrow; tapping it opens the item. `fired_at` syncs, so the user's other
  devices stay quiet. The alarm is set again after a reboot or an app update.
- Layouts: tabs on narrow screens (Fold cover), rail + feed (main screen
  portrait), rail + list + detail split at the hinge (main screen landscape).
- Sync: email/password sign-in, outbox push, paged pull with per-field HLC
  last-writer-wins, rejected ops reverted to the server's values, blob upload
  and lazy download, WebSocket nudge in the foreground, WorkManager when closed.
  Signing out wipes local data.

## Not built yet

- Assignees and sharing (PRD M4).
- Recurring and geo reminders (PRD P2).
- P1 capture extras: inline `!`/`@tomorrow` syntax, group picker in the share sheet.
- Search, filters, snooze swipe, multi-select.
- Geist fonts: platform sans and mono stand in.
- Link preview images (cards show a link glyph).

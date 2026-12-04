# BrainRAM

A capture-first app for things to deal with later. Type or share something and it
lands in the right place: `#group` in the text files it, anything unfiled goes to
the Inbox. Works offline and syncs across devices through a self-hosted server.

| Directory | What | Stack |
| --- | --- | --- |
| [`backend/`](backend/README.md) | Sync server: auth, push/pull sync, blobs, link previews | Rust, axum, sqlx, Postgres |
| [`android/`](android/README.md) | Android client, offline-first | Kotlin, Jetpack Compose, Room |

Each directory is built on its own; see its README for build, test and
configuration details. The sync protocol the two share is documented in
[`backend/README.md`](backend/README.md#sync-protocol).

## Run both locally

1. Start the server (needs Postgres):

   ```sh
   cd backend
   createdb brainram
   DATABASE_URL=postgres://localhost/brainram JWT_SECRET=$(openssl rand -hex 32) cargo run
   ```

2. Build and install the app:

   ```sh
   cd android
   ./gradlew :app:installDebug
   ```

3. Point the app at the server in Settings. From the emulator use
   `http://10.0.2.2:8080`; from a USB-connected phone run
   `adb reverse tcp:8080 tcp:8080` and use `http://localhost:8080`. Other servers
   need HTTPS.

The first account to register can always sign up; further sign-ups need
`REGISTRATION_OPEN=true` on the server.

## Status

Built: capture, groups, Inbox, Done archive, share target, swipe to delete or move,
reminders, offline sync with per-field last-writer-wins, attachments, link previews.
Not built yet: sharing groups, assignees, recurring and location reminders. Each
README's "Not built yet" section has the details.

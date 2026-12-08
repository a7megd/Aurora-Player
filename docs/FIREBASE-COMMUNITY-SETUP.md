# Whisper Player Firebase community setup

The Android app uses Firebase Authentication (email/password) and Cloud Firestore.

## Console checklist
1. In Firebase Authentication > Sign-in method, enable **Email/Password** (not Email link).
2. Create the default Firestore database in Production mode.
3. Open Firestore > Rules, replace the rules with the contents of `overrides/firestore.rules`, then Publish.
4. Keep the Firebase project on Spark while testing. Watch Authentication and Firestore usage quotas before inviting a large audience.

## Study rooms and room permissions

The Android study-room feature stores room documents in `studyRooms`. The rules in
`overrides/firestore.rules` must be published to the same Firebase project used by
the installed app before create/join/live updates can work.

From the repository root, after installing the Firebase CLI and signing in:

```bash
firebase login
firebase deploy --only firestore:rules --project YOUR_FIREBASE_PROJECT_ID
```

Replace `YOUR_FIREBASE_PROJECT_ID` with the project ID shown in Firebase Console
(Project settings > General). The repository's `firebase.json` points Firestore
deployment at `overrides/firestore.rules`.

If a room action fails with `PERMISSION_DENIED`, check that the signed-in account is
authenticated in the same Firebase project and that the latest rules were published.
The app cannot publish Firestore rules from a normal Android installation.

Study-room voice/video currently opens a unique Jitsi meeting in the browser or Jitsi
app; it is not an embedded in-app WebRTC call. Camera and microphone permissions are
granted by the user in that meeting app/site.

## Account flow
- New users register with display name, email and password.
- The app sends an email verification link. Access to the player and community is granted only after verification.
- Password reset is sent by email.
- Firestore stores only public display name and aggregate play/listening counters. It does not store email addresses, local filenames, track titles, or audio files.

## Community statistics
- The leaderboard ranks the top 25 profiles by aggregate listening time.
- Counts are approximate client-reported usage statistics, not tamper-proof competitive scores. Strong anti-cheat validation would require trusted server-side processing.
- No profile photo upload is included in this free-tier MVP; the UI uses the display name.

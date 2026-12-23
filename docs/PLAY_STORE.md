# Google Play checklist for Showjumping Slow-Mo

Answers to enter in Play Console, based on how the app works. Check them against the current Play Console wording when you fill the forms in.

## Files

- Upload the **`.aab`** attached to each GitHub release (Production or Closed testing -> Create release). Play needs the bundle, not the APK.
- Play requires the bundle to be signed with your **upload key**. Add the `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` repository secrets (see README) before building the release you upload. Builds without them are debug-signed and Play will reject them.
- Target API level: **36**. Version code increases with every CI run, as Play requires.

## Privacy policy URL

`https://github.com/chrisnewmanwork-web/video-slow-mo/blob/main/PRIVACY.md`

(Add a contact email to `PRIVACY.md` first if you want one shown; the policy currently points to the repository's issue tracker.)

## Data safety form

| Question | Answer |
| --- | --- |
| Does your app collect or share any of the required user data types? | **No** |
| Is all of the user data collected by your app encrypted in transit? | Not applicable (nothing is collected or transmitted) |
| Do you provide a way for users to request that their data be deleted? | Not applicable (no data is collected) |

Why this is accurate: the app has no internet permission, no account, no analytics, no ads and no server. Videos are processed on the device only. Settings are stored locally in the app's private storage. Data that stays on the device and is never sent off it does not count as "collected".

If you later add anything that goes online (analytics, crash reporting, ads, cloud features), the form and `PRIVACY.md` must be updated first.

## App content declarations

- **Privacy policy:** URL above.
- **Ads:** No, the app contains no ads.
- **App access:** All functionality is available without login or special access.
- **Target audience:** 13+ (or 18+ if you prefer); not designed for children.
- **Content rating questionnaire:** no violence, sexual content, gambling, user-generated content sharing or location sharing. The app edits the user's own videos locally.
- **Government app / financial features / health features / news app:** No.
- **Permissions:** the app declares no internet or storage permissions. Videos are chosen with the Android photo picker, so the Photos and videos permission declaration is not needed. It does declare the foreground-service permissions and `POST_NOTIFICATIONS` (see below).
- **Foreground service declaration (Policy > App content):** Play asks you to declare each foreground service type. Declare **Media processing** (used while exporting a video) and **Data sync** (used as the fallback on Android 14 and while detecting jumps). Describe the use as: "Exporting or analysing the user's own video on the device; the service shows a progress notification with a Cancel button so the work continues when the screen locks." Play may ask for a short screen recording showing the notification; the Demo video workflow or a phone recording of an export works.
- **Notifications:** the app only posts its own progress and "finished" notifications and asks for permission once, after the first video is chosen. The app works if it is refused.
- **Advertising ID:** not used.

## Store listing (suggested)

- **Name:** Showjumping Slow-Mo
- **Short description:** Automatically slow down the jumps in your showjumping videos.
- **Full description:** Showjumping Slow-Mo finds the horse in your video, suggests the jumps to slow down, and exports a smooth slow-motion clip with extra frames generated for a professional look. Draw your own speed curve, pinch to zoom the timeline, and keep the sound in sync. Everything runs on your phone: no account, no ads and no uploads.
- **Screenshots:** at least 2 phone screenshots (take them from the app on your phone).
- **Icon:** 512 x 512 PNG, export from the app's logo artwork.
- **Category:** Video Players & Editors.

## Before the first production release

- Personal developer accounts need a **closed test with at least 12 testers for 14 continuous days** before applying for production access, and device verification through the Play Console mobile app.
- Do a final check on a real phone, including a 16 KB page-size device or emulator if you can: Play requires apps targeting Android 15 and above to support 16 KB memory pages. This build uses a MediaPipe version that is meant to support it, but it has not been tested on one.


## Support contact and About line

The app's About line links to the privacy policy and to the GitHub issues page for support. Play also requires a **contact email** on the store listing (Store settings > Store listing contact details). Use an address you are happy to show publicly.

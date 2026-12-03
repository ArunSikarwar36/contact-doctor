# Contact Doctor

Android app that removes a contact from call history (without deleting the saved contact), and finds and deletes contacts that won't delete normally.

**Download:** [ContactDoctor.apk](ContactDoctor.apk) (Android 8.0+)

## Call history mode (default)

Type a contact's name or number. The app lists every call with that contact (date, type, duration) and deletes only those calls. The saved contact is not touched.

Calls are matched by:
- the name stored in call history,
- the number, with or without `+91` / `0` and spaces,
- the numbers of saved contacts whose name matches, so calls with no stored name are found too.

Calls made in WhatsApp, Telegram and similar apps are kept inside those apps, so this app can't delete them.

## Contacts mode

Searches every place Android stores a contact and explains why a copy won't delete:

| Where | Why it sticks |
|---|---|
| Phone storage | Usually deletes normally |
| Google / Xiaomi / Samsung cloud | The cloud copy syncs it back |
| WhatsApp, Telegram, Truecaller… | Read-only account; the app re-creates it |
| SIM card | The phone re-imports it from the SIM |
| "Marked deleted" leftovers | The owning app never finished deleting it |
| Your "Me" profile card | The Contacts app won't delete it |

Actions: **Delete** (normal delete), **Purge** (removes it from the contacts database immediately), **Pause sync / Sync now**, and **Delete from every place**. After each action the app searches again and reports what is gone and what is still there.

## Build

Kotlin + Jetpack Compose, minSdk 26.

```
gradlew assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

# Onyx automation feature patch

This archive contains only changed/new files, preserving their paths relative to the project root. It is not the full browser source archive.

Copy the contents of this folder into the root of your existing `onyx-browser-brave-main` checkout and allow the files to overwrite the matching paths.

New files:
- `app/src/main/java/com/onyx/browser/automation/AutomationAdvanced.kt`
- `app/src/main/java/com/onyx/browser/automation/AutomationOcrFallback.kt`
- `docs/automation-advanced-implementation.md`

The documentation file lists included features and remaining limitations. In particular, Android WebView sessions still share the app WebView cookie/storage profile; full per-run browser-profile isolation is not implemented in this patch.

# Onyx Browser automation improvements

## Included in this change set

- Scanner v23: semantic/autocomplete field detection for DOB year and country code, Huawei country selector trigger targeting, custom-select recognition, open Shadow DOM traversal, and bounded same-origin iframe traversal.
- Executor e3: re-querying selectors at action time plus click/type/key/scroll/drag/mouse/waitFor/assert/condition/clear-origin-storage commands. The executor walks open Shadow DOM and relays commands to matching child frames when the executor is installed there.
- Script format migration: existing JSON scripts continue to load with defaults. New scripts can store action parameters, retry budgets, timeouts, hidden-run preference, bounded parallel count, and QA temporary-email allowlists.
- Script editor: hidden-WebView mode, per-script requested parallel count, temporary QA inbox settings, and an advanced action editor.
- Run coordinator/dashboard: independent WebView instances, bounded queue (maximum two concurrent runs), progress, remaining steps, recent logs, errors, stop and retry controls.
- Hidden mode: recording remains in the visible browser; execution uses a visually hidden WebView and does not block normal page requests, JavaScript, storage APIs, images, or fetch/XHR.
- Mail.tm QA provider: one inbox per run, allowlisted inbox domains, allowlisted target hosts, global account-creation pacing, OTP extraction, verification-link extraction restricted to allowed hosts, and best-effort account deletion.
- OCR fallback: ML Kit text recognition can locate and tap visible text labels when a button/link cannot be found through DOM selectors.
- Foreground keep-alive notification for user-started long-running sessions, subject to Android foreground-service/background limits.

## Important limitations to validate on device

- Android WebView does not expose a per-instance cookie/localStorage profile. Each run has a separate WebView and DOM/executor state, but this implementation still shares the app's WebView profile/cookie store. Do not use parallel runs when the test requires separate authenticated accounts until process-level WebView data-directory isolation is implemented.
- Hidden mode is a visually hidden WebView, not native Chromium headless mode. It requires an Activity context to attach the WebView; background execution remains subject to Android process and foreground-service limits.
- Hidden/parallel runs use the new self-contained runner. CAPTCHA steps stop with an explicit request for visible human interaction. Clear-site-data steps clear origin storage but do not clear the global cookie jar, to avoid logging out other active sessions.
- OCR is a fallback for visible button/link text, not a replacement for DOM field detection. First use may require the ML Kit model to become available.
- The Mail.tm service is a third-party disposable-email service. Use only for QA accounts and sites you own or are authorized to test. Temporary-email features are disabled by default and require explicit inbox-domain, target-host, and verification-link-host allowlists.
- The Android Gradle build and device/browser interaction tests were not run in this environment because the Gradle 8.10.2 distribution was not cached and the environment could not reach services.gradle.org. JavaScript syntax checks were run successfully.

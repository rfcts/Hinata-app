# Hinata App

WebView companion app jo Termux server wala Hinata page kholta hai (`http://localhost:4040/hinata.html`).
Address app ke andar hi badal sakte ho (error page par).

## Build
`git push` karte hi GitHub Actions APK banata hai:
GitHub repo → Actions → latest run → Artifacts → `hinata-apk`

## Live Android controls
Bottom control panel keeps core toggles together:
- `MIC ON/OFF` — continuous wake-word listening (`hey hinata` / `hi hinata`)
- `SCREEN/STOP SCREEN` — live screen sharing via `MediaProjection` (with small floating preview)
- `AI CONTROL / START AI / STOP AI` — arms/disarms `HinataAccessibilityService` (red **H STOP** badge disarms immediately from any app)
- `CALL AI ON/OFF` — enables incoming call auto-answer + Fish Audio TTS setup

## Safety model
- Password field contents are never exposed in `getVisibleUi`.
- Normal taps, swipes, scrolls, text entry, and system actions execute immediately while AI control is armed.
- Critical actions matching **payments**, **deletes**, or **uninstalls** ask for on-screen approval (**Allow once** / **Cancel**) before acting.
- The red **H STOP** overlay disables control immediately from any app.

## Native JS Bridge (`HinataApp`)
All control methods require `const token = window.HinataNativeSession;` (injected only for the configured server origin).

### Screen & UI inspection
```js
const info = JSON.parse(HinataApp.getScreenInfo(token)); // width, height, densityDpi, density, rotation
const ui = JSON.parse(HinataApp.getVisibleUi(token)); // rich nodes with text, description, hint, viewId, bounds, center, flags
const pkg = HinataApp.getForegroundApp(token);
const frame = HinataApp.getLatestScreenFrame(token); // JPEG base64 from MediaProjection screen share
const sharing = HinataApp.isScreenShareActive(token);
HinataApp.requestScreenshot(token); // Android 11+ Accessibility screenshot (no MediaProjection needed)
const shot = HinataApp.getLatestScreenshot(token); // read after 'hinata-screenshot' event
```

### Accessibility control & gestures
```js
HinataApp.movePointer(token, x, y);
const id1 = HinataApp.requestTap(token, x, y);
const id2 = HinataApp.requestLongPress(token, x, y, 700);
const id3 = HinataApp.requestSwipe(token, x1, y1, x2, y2, 350);
const id4 = HinataApp.requestPinch(token, cx, cy, 100, 300, 400);
const id5 = HinataApp.requestScroll(token, "down"); // up | down | left | right
const id6 = HinataApp.requestClickByText(token, "Search", false); // exact=false
const id7 = HinataApp.requestTypeText(token, "Hello");
const id8 = HinataApp.requestTypeInto(token, "lofi beats", "search", true, true); // fieldHint, clearFirst, submit
HinataApp.pressEnter(token); // Android 11+
HinataApp.clearFocusedText(token);
HinataApp.performGlobalAction(token, "home"); // back | home | recents | notifications | quick_settings | power_dialog | split_screen | lock_screen | screenshot | dismiss_notification_shade
HinataApp.getUiActionStatus(token, id1); // pending | running | completed | denied | cancelled | failed | unknown
HinataApp.cancelUiAction(token, id1);
HinataApp.setUiAutomationArmed(token, true);
```

### Apps, intents & device actions
```js
const apps = JSON.parse(HinataApp.listInstalledApps(token)); // [{ name, packageName }]
HinataApp.openApp(token, "YouTube"); // app name or package name
HinataApp.openUrl(token, "https://example.com");
HinataApp.openSettings(token, "wifi"); // wifi | bluetooth | display | sound | battery | location | apps | accessibility | notifications | dnd | write_settings | default_apps | ...
HinataApp.dialNumber(token, "+919876543210");
HinataApp.makeCall(token, "+919876543210"); // direct call if CALL_PHONE granted, else dialer
HinataApp.sendSms(token, "+919876543210", "Hi!", false); // sendDirectly=true requires SEND_SMS
HinataApp.openWhatsAppChat(token, "919876543210", "Hello!");
HinataApp.shareText(token, "Check this out", "Share");
HinataApp.setAlarm(token, 7, 30, "Wake up", false);
HinataApp.setTimer(token, 300, "Tea", false);
HinataApp.showAlarms(token);
HinataApp.showTimers(token);
HinataApp.setTorch(token, true);
HinataApp.setVolume(token, "media", 60, true); // media | ring | alarm | notification | call
HinataApp.adjustVolume(token, "media", "up", true); // up | down | mute | unmute | toggle_mute
HinataApp.setRingerMode(token, "vibrate"); // normal | vibrate | silent (silent needs DND access)
HinataApp.setBrightness(token, 50); // requires WRITE_SETTINGS
HinataApp.mediaControl(token, "play_pause"); // play_pause | play | pause | next | previous | stop
HinataApp.setClipboard(token, "copied text");
const clip = HinataApp.getClipboard(token);
HinataApp.vibrate(token, 200);
const status = JSON.parse(HinataApp.getDeviceStatus(token)); // battery, network, volumes, torch, flags, time
HinataApp.requestActionPermissions(token); // requests CALL_PHONE, SEND_SMS, POST_NOTIFICATIONS
```

### Notifications (enable *Hinata Notification Reader* in Android settings)
```js
const enabled = HinataApp.isNotificationAccessEnabled(token);
const list = JSON.parse(HinataApp.getNotifications(token)); // [{ key, packageName, appName, title, text, canReply, ... }]
HinataApp.replyToNotification(token, key, "On my way!");
HinataApp.dismissNotification(token, key);
HinataApp.dismissAllNotifications(token);
```

### Incoming call AI & Fish TTS
```js
HinataApp.configureFishTts(token, "FISH_API_KEY", "85759ebb9f0141a3a64960b950d1b276", "https://api.fish.audio/v1/tts", "Hello, this is Hinata.");
const ttsConfig = JSON.parse(HinataApp.getFishTtsConfig(token)); // never exposes API key
HinataApp.speakCallText(token, "Hello!");
HinataApp.stopCallTts(token);
const callState = JSON.parse(HinataApp.getCallState(token)); // state, number, callerName, hasCall
HinataApp.answerCurrentCall(token);
HinataApp.endCurrentCall(token);
HinataApp.setCallMuted(token, false);
HinataApp.setCallSpeaker(token, true);
```

## Events dispatched to `window`
- `hinata-wake-word` — `{ phrase }`
- `hinata-screen-frame` — `{ width, height }`
- `hinata-screen-share-status` — `{ active }`
- `hinata-screenshot` — `{ ready }`
- `hinata-ai-control-status` — `{ connected, armed }`
- `hinata-notification` — `{ key, packageName, appName, title, text, canReply, ... }`
- `hinata-call-state` — `{ state, number, callerName, hasCall }`
- `hinata-call-utterance` — `{ text }`
- `hinata-tts-status` — `{ status, detail }` (`loading` | `speaking` | `completed` | `stopped` | `error`)

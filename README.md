# Hinata App (Phase 1)

WebView app jo Termux server wala hinata page kholta hai (http://localhost:4040/hinata.html).
Address app ke andar hi badal sakte ho (error page par).

## Build
`git push` karte hi GitHub Actions APK banata hai:
GitHub repo -> Actions -> latest run -> Artifacts -> hinata-apk

## Android app control
Hinata can read visible accessibility labels and control other apps after you enable
**Hinata AI control** in Android Accessibility settings and tap **START AI CONTROL**.
The red **H STOP** badge disables control immediately. Password/editable field contents
are not included in the UI snapshot. Text entry always asks for approval; risky or
unlabeled taps/swipes ask before acting (risk detection uses button text and is heuristic).

The live Android control panel keeps the mic, screen sharing, and AI control together:
`MIC ON/OFF`, `SCREEN/STOP SCREEN`, and `START AI/STOP AI`. Screen sharing shows a
small live preview while the panel remains available.

The configured Hinata page can use this native bridge:

```js
const token = window.HinataNativeSession;
const visibleUi = JSON.parse(HinataApp.getVisibleUi(token));
HinataApp.movePointer(token, x, y);
const actionId = HinataApp.requestTap(token, x, y);
const actionStatus = HinataApp.getUiActionStatus(token, actionId);
const swipeId = HinataApp.requestSwipe(token, x1, y1, x2, y2, 400);
const typeId = HinataApp.requestTypeText(token, text);
const screenFrame = HinataApp.getLatestScreenFrame(token);
HinataApp.cancelUiAction(token, actionId);
```

Coordinates in `visibleUi` are screen pixels. The AI webpage must call these methods
to make the assistant act. Action IDs can be polled until their status is `completed`,
`denied`, `cancelled`, or `failed`. This repository provides the Android control layer.

## Incoming call AI (foundation)

The app includes an Android `InCallService` for SIM incoming calls and a configurable
Fish AI Studio TTS player. Tap **CALL AI OFF** in the live control panel to enable:

- Android asks for call permissions.
- Android asks you to make Hinata the default dialer.
- The app answers each incoming call when the toggle is enabled.
- Microphone recognition results are sent to the Hinata page as
  `hinata-call-utterance`; the page can reply through
  `HinataApp.speakCallText(token, text)`.

Configure Fish TTS from the localhost Hinata page:

```js
HinataApp.configureFishTts(
  window.HinataNativeSession,
  "FISH_API_KEY",
  "85759ebb9f0141a3a64960b950d1b276",
  "https://api.fish.audio/v1/tts",
  "Hello, this is Hinata."
);
```

Do not commit API keys. The app stores the runtime key with Android Keystore-backed
AES/GCM encryption. Tap **CALL AI OFF** for the one-time setup dialog and enter the
key on the device. The exact Fish API request/response format must match the account's
API documentation. Android OEM behavior and carrier restrictions can prevent automatic
answering; recording calls requires local legal compliance and caller consent.

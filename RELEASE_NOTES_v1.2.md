# Yaad v1.2 — Offline Sindhi/Urdu OCR

## What's new
- **Sindhi/Urdu text recognition, fully offline.** Sindhi and Urdu screenshots are now read on-device and become searchable by keyword, alongside the existing English OCR and meaning search.
- **No design changes.** The app looks exactly the same. One new Settings section, "Sindhi / Urdu text", with **Auto** (default: Sindhi OCR runs only when English OCR finds little or no text) and **Always check** (runs on every screenshot, for mixed English+Sindhi images).
- **Still 100% offline.** No internet permission, no account, no tracking. All processing stays on your phone.
- Sindhi text is keyword-searchable. Meaning (semantic) search remains English-only in this version.

## Credit — where this feature came from
The Sindhi OCR models and approach are by **Hello Sindh**:
- Models: https://huggingface.co/hellosindh/Sindhi-OCR
- Code: https://github.com/Hellosindh/sindhi-ocr
- License: MIT (free to use, change and fine-tune, including commercially). Full license text is in `licenses/SindhiOCR-MIT.txt`; attribution is in `THIRD_PARTY_NOTICES.md` and the app's About section.

What was taken and adapted for Yaad:
- The **line-reader model** (`ocr_v4`) and **line-detector model** (`linedet`) — converted to int8 ONNX (~8.5 MB + ~8.1 MB) and bundled in the APK. The layout and table models were not used; screenshots don't need them.
- The **CTC decoding, visual-to-logical text order conversion, and heh-normalization logic**, ported from their Python code to Kotlin.
- Models run on the ONNX Runtime already bundled in Yaad for meaning search — no new runtime added.

## Size and testing
- APK size: ~63 MB debug build (grew from ~31 MB in v1.1 because of the two bundled OCR models).
- Verified before release: pipeline test on Sindhi WhatsApp-style screenshots (light and dark mode) read 10/10 lines correctly; unit tests pass.
- **Phone test pending:** please test on a real phone and report any Sindhi/Urdu screenshots that read poorly. Small Urdu Nastaliq text may be imperfect.

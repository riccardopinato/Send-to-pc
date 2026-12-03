# Signed QA request — TLS local diagnostics v1.28.3

Code SHA: `ff982b3b50c887c4fa5cb4c96045e08fa91d5de0`
Package: `com.riccardopinato.inviaalpc`, versionName 1.28.3, versionCode 47.
This QA build does not claim to fix the Windows curl (35) regression. Its TLS 1.2/1.3 health probe uses certificate pinning, not a bypass, and presents sanitized error details directly on the Android screen. Signed release must verify the permanent APK signing identity, use Google demo ads, and remain unmerged and not Store-ready until physical QA.

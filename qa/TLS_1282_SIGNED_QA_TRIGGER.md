# Signed QA trigger — v1.28.2

This branch is for signed QA, not Google Play distribution.

Code baseline: `125b9808716eb4a436172fff25854218d46417bb` (PR #42).

Only this QA evidence marker differs from the code candidate. The workflow must verify APK signing cert, versionCode 46, test advertising IDs and artifact SHA-256. Browser and physical-device tests remain NOT VERIFIED.

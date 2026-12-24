#!/data/data/com.termux/files/usr/bin/bash
echo "=== 1. Git Status ==="
git log -1 --oneline

echo "=== 2. Lens Fix Check (SimpleGoogleOverlay.kt) ==="
grep -q "com.google.ar.lens" app/src/main/java/com/floatink/pro/SimpleGoogleOverlay.kt && echo "PASS: com.google.ar.lens present" || echo "FAIL: com.google.ar.lens missing"
grep -q "clipData" app/src/main/java/com/floatink/pro/SimpleGoogleOverlay.kt && echo "PASS: clipData present" || echo "FAIL: clipData missing"
grep -q "grantUriPermission" app/src/main/java/com/floatink/pro/SimpleGoogleOverlay.kt && echo "PASS: grantUriPermission present" || echo "FAIL: grantUriPermission missing"

echo "=== 3. Main Thread Check (FloatingInkService.kt) ==="
grep -q "getMainLooper()" app/src/main/java/com/floatink/pro/FloatingInkService.kt && echo "PASS: Main thread Handler present" || echo "FAIL: Main thread Handler missing"
grep -q "GOOGLE_SEARCH_SCREEN_SCREEN" app/src/main/java/com/floatink/pro/FloatingInkService.kt && echo "FAIL: Double _SCREEN typo found!" || echo "PASS: No _SCREEN typo"

echo "=== 4. GitHub Actions Latest Build ==="
gh run list --limit 1 --json status,conclusion,displayTitle,databaseId

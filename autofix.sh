#!/bin/bash
MAX_TRIES=3
for i in $(seq 1 $MAX_TRIES); do
  echo "=== कोशिश $i/$MAX_TRIES: GitHub Actions चेक कर रहा हूँ ==="
  LATEST_RUN=$(gh run list --limit 1 --json databaseId,conclusion -q '.[0]')
  RUN_ID=$(echo "$LATEST_RUN" | grep -o '"databaseId":[0-9]*' | cut -d':' -f2)
  STATUS=$(echo "$LATEST_RUN" | grep -o '"conclusion":"[^"]*"' | cut -d'"' -f4)

  if [ "$STATUS" = "success" ]; then
    echo "बिल्ड पास हो गया (SUCCESS)!"
    exit 0
  fi

  if [ "$STATUS" = "failure" ]; then
    echo "बिल्ड #$RUN_ID फेल हुआ। एरर लॉग निकाल रहा हूँ..."
    gh run view "$RUN_ID" --log-failed | tail -n 120 > error_snippet.txt

    echo "Gemini (Aider) एरर फिक्स कर रहा है..."
    aider --model gemini/gemini-2.5-pro \
      --yes-always \
      --auto-commits \
      --message "Fix the C++/NDK/Kotlin/Gradle build error shown in error_snippet.txt. Read the relevant source files, fix the root cause cleanly without breaking existing code." \
      error_snippet.txt

    git push origin HEAD
    echo "नया बिल्ड शुरू हो गया है, उसके पूरा होने का इंतज़ार कर रहा हूँ..."
    sleep 5
    NEW_ID=$(gh run list --limit 1 --json databaseId -q '.[0].databaseId')
    gh run watch "$NEW_ID"
  else
    echo "बिल्ड अभी चल रहा है या स्टेटस '$STATUS' है। इंतज़ार कर रहा हूँ..."
    gh run watch "$RUN_ID"
  fi
done

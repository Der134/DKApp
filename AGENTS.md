# DKApp cloud development

This branch contains the Android application from R60 and its regression tests. Treat earlier milestone reports as historical. Local evidence archives, training tools outside the application repository, private media, signing keys and device results are outside this workspace.

## Review before publishing

- Work in this conversation's checkout. Keep changes available in Review Changes. Do not commit, push, create pull requests, merge, tag, publish, deploy, change visibility, or write to main without explicit new approval.
- Never request credentials or upload recordings, reference transcripts, private test results, hardware identifiers or weights. Do not run adb, device tests, training, cloud compute jobs, publishing scripts or paid services. Network access for build setup is limited to existing build dependencies and the pinned submodule.
- Preserve the offline application constraints in .agents/rules/project_rules.md. Keep the microphone-free diagnostic variant and its checks. Preserve test expectations and test counts. Previously seen fixtures are regression cases. Use new synthetic cases for additional tests.
- Give each file one writer. Serialize Gradle runs. If a task requires more access, leave it blocked and continue independent work. No automatic permission changes.

## Verification

The repository setup runs `bash .agents/setup-android.sh`. If it reports SETUP_INCOMPLETE, identify missing prerequisites. Never accept license terms on behalf of the owner. Use a JDK compatible with Gradle 9.3.1 and AGP 9.1, preferably JDK 21. The Android project targets Java 17.

Run these from the root, one at a time, with no signing configuration:

```bash
./gradlew --no-parallel --max-workers=2 -PdkappResearchAppId=com.dkapp.iso.r60 -PdkappDisableMicCapture=true testDebugUnitTest :core-danish-nlp:test
./gradlew --no-parallel --max-workers=2 -PdkappResearchAppId=com.dkapp.iso.r60 -PdkappDisableMicCapture=true :app:assembleDebug :app:assembleDebugAndroidTest
git diff --check
git status --short
```

Report changed files, tests run, XML counts by module, failures, skipped checks and open decisions in the conversation. Keep build products and logs out of Git. A debug build does not establish device readiness, speech accuracy or permission to train.

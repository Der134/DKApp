#!/usr/bin/env bash
# Antigravity runs this from the repository in each new remote conversation.
set -euo pipefail
cd "$(dirname "$0")/.."

for file in gradle/wrapper/gradle-wrapper.jar core-asr/src/main/assets/models/silero_vad.onnx \
    third_party/{sherpa-onnx/sherpa-onnx-2.0.3,piper-phonemize/piper-phonemize-1.6.1-slim}.aar; do
  test -s "$file" || { echo "Missing tracked asset: $file" >&2; exit 1; }
done
echo 'b3a875ddc1f044746e1b1a55f645584505f4a10438c1afea9f15e92a7c42ec13  gradle/wrapper/gradle-wrapper.jar' | sha256sum -c -

# Never switch an already initialized submodule or update it to a moving branch.
sub=third_party/llama.cpp
if [[ ! -e "$sub/.git" ]]; then
  git submodule update --init --depth 1 -- "$sub"
fi
[[ "$(git -C "$sub" rev-parse HEAD)" == "$(git rev-parse "HEAD:$sub")" ]] || {
  echo 'llama.cpp does not match the gitlink' >&2
  exit 1
}
test -s "$sub/CMakeLists.txt"

if [[ -z "${JAVA_HOME:-}" ]] && ! command -v javac >/dev/null; then
  echo 'SETUP_INCOMPLETE: provide a JDK (recommended 21) and rerun bash .agents/setup-android.sh' >&2
  exit 0
fi
bash ./gradlew --version

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
manager="$(command -v sdkmanager || true)"
if [[ -z "$sdk" && "$manager" == */cmdline-tools/*/bin/sdkmanager ]]; then
  sdk="${manager%/cmdline-tools/*}"
fi
if [[ -z "$sdk" ]]; then
  for dir in "$HOME/Android/Sdk" /opt/android-sdk /usr/local/lib/android/sdk; do
    if [[ -d "$dir" ]]; then sdk="$dir"; break; fi
  done
fi
if [[ -z "$sdk" || ! -d "$sdk" ]]; then
  echo 'SETUP_INCOMPLETE: Android SDK missing. Configure ANDROID_HOME, then rerun bash .agents/setup-android.sh.' >&2
  exit 0
fi
if [[ -x "$sdk/cmdline-tools/latest/bin/sdkmanager" ]]; then
  manager="$sdk/cmdline-tools/latest/bin/sdkmanager"
fi
missing=()
[[ -f "$sdk/platforms/android-36/android.jar" ]] || missing+=('platforms;android-36')
[[ -x "$sdk/build-tools/36.0.0/aapt2" ]] || missing+=('build-tools;36.0.0')
[[ -f "$sdk/ndk/28.2.13676358/source.properties" ]] || missing+=('ndk;28.2.13676358')
[[ -x "$sdk/cmake/3.22.1/bin/cmake" ]] || missing+=('cmake;3.22.1')
if (( ${#missing[@]} )); then
  if [[ -z "$manager" || ! -s "$sdk/licenses/android-sdk-license" ]]; then
    echo "SETUP_INCOMPLETE: check sdkmanager and SDK licenses. Missing: ${missing[*]}" >&2
    exit 0
  fi
  "$manager" --sdk_root="$sdk" "${missing[@]}" </dev/null
fi
test -f "$sdk/platforms/android-36/android.jar"
test -x "$sdk/build-tools/36.0.0/aapt2"
test -f "$sdk/ndk/28.2.13676358/source.properties"
test -x "$sdk/cmake/3.22.1/bin/cmake"
if [[ ! -e local.properties ]]; then
  if command -v cygpath >/dev/null; then sdk="$(cygpath -m "$sdk")"; fi
  printf 'sdk.dir=%s\n' "$sdk" > local.properties
fi
bash ./gradlew --no-daemon --no-parallel --max-workers=2 help
echo 'SETUP_READY: project configuration checked. Unit tests and APK builds are separate.'

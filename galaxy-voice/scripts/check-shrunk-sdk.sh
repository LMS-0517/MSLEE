#!/usr/bin/env bash
# 릴리스 빌드는 쓰지 않는 코드를 덜어 낸다(R8). 덜어 낸 뒤에도 Claude 호출이 되는지 확인한다.
# 릴리스와 같은 규칙으로 Claude 클라이언트와 그 라이브러리를 줄이고, 줄어든 코드만으로 가짜 서버 테스트를 돌린다.
# Claude SDK 버전을 올리거나 proguard-rules.pro를 고친 뒤에는 꼭 돌린다.
# 사용: bash galaxy-voice/scripts/check-shrunk-sdk.sh
set -euo pipefail
export LC_ALL=C.UTF-8 LANG=C.UTF-8

PROJ="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-$HOME/android-sdk}"
R8_JAR="$SDK/build-tools/36.0.0/lib/d8.jar"
JAVA_HOME_DIR="$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/app" "$WORK/rules"

# 1) 컴파일하고, 테스트가 쓰는 라이브러리 목록을 얻는다
cat > "$WORK/printcp.init.gradle.kts" <<'EOF'
allprojects {
    afterEvaluate {
        if (name == "app") {
            tasks.register("printTestCp") {
                doLast {
                    val type = Attribute.of("artifactType", String::class.java)
                    configurations.getByName("debugUnitTestRuntimeClasspath").incoming
                        .artifactView { attributes { attribute(type, "android-classes-jar") } }
                        .files.forEach { println("CP:" + it.absolutePath) }
                }
            }
        }
    }
}
EOF
cd "$PROJ"
./gradlew --no-daemon -q --console=plain -I "$WORK/printcp.init.gradle.kts" \
  :app:compileReleaseKotlin :app:compileDebugUnitTestKotlin :app:printTestCp > "$WORK/gradle.out"
# 순수 자바 라이브러리만(안드로이드 전용 묶음과 앱 자신은 제외)
grep '^CP:' "$WORK/gradle.out" | sed 's/^CP://' | grep 'modules-2/files-2.1' | grep -v '/androidx\.' > "$WORK/jars.txt"

# 2) 앱 코드 중 폰 없이 도는 부분(Claude 클라이언트·핵심 로직)과 그 테스트
(cd "$PROJ/app/build/tmp/kotlin-classes/release" \
  && find com/mslee/galaxyvoice/agent com/mslee/galaxyvoice/core -name '*.class' -print0 | xargs -0 cp --parents -t "$WORK/app")
(cd "$PROJ/app/build/tmp/kotlin-classes/debugUnitTest" \
  && find . -name 'ClaudeLlmClientTest*.class' -print0 | xargs -0 cp --parents -t "$WORK/app")
(cd "$WORK/app" && jar cf "$WORK/app-under-test.jar" .)

# 3) 규칙: 라이브러리가 함께 주는 규칙 + 앱 규칙 + 이 검사에만 쓰는 규칙
i=0
while read -r j; do
  i=$((i + 1))
  unzip -o -q "$j" 'META-INF/proguard/*' -d "$WORK/rules/$i" 2>/dev/null || true
done < "$WORK/jars.txt"
{
  find "$WORK/rules" -name '*.pro' -print0 | sort -z | xargs -0 cat
  echo
  cat "$PROJ/app/proguard-rules.pro"
  cat <<'EOF'

# --- 이 검사에서만: 테스트 진입점과 테스트 도구는 통째로 둔다 ---
-keep class com.mslee.galaxyvoice.** { *; }
-keep class org.junit.** { *; }
-keep class junit.** { *; }
-keep class org.hamcrest.** { *; }
-keep class okhttp3.mockwebserver.** { *; }
-keepattributes *Annotation*
-dontwarn **
EOF
} > "$WORK/rules.pro"

# shellcheck disable=SC2046
java -cp "$R8_JAR" com.android.tools.r8.R8 \
  --classfile --release --lib "$JAVA_HOME_DIR" --pg-conf "$WORK/rules.pro" --output "$WORK/shrunk.jar" \
  "$WORK/app-under-test.jar" $(tr '\n' ' ' < "$WORK/jars.txt") 2> "$WORK/r8.log" \
  || { tail -30 "$WORK/r8.log"; exit 1; }

core="$(grep 'anthropic-java-core' "$WORK/jars.txt")"
echo "Claude SDK 클래스: 원본 $(unzip -l "$core" | grep -c '\.class$')개 → 줄인 뒤 $(unzip -l "$WORK/shrunk.jar" | grep 'com/anthropic/' | grep -c '\.class$')개"

# 4) 줄어든 코드만으로 테스트
java -cp "$WORK/shrunk.jar" org.junit.runner.JUnitCore com.mslee.galaxyvoice.ClaudeLlmClientTest 2>&1 \
  | grep -vE '^Picked up' | tee "$WORK/junit.out"
grep -q '^OK (' "$WORK/junit.out" || { echo "줄인 코드에서 Claude 클라이언트 테스트가 실패했습니다." >&2; exit 1; }
echo "확인 완료: 줄인 뒤에도 Claude 클라이언트가 동작합니다."

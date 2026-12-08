# 릴리스 빌드의 코드 축소 규칙. Claude SDK·Jackson·코틀린 리플렉션에 필요한 규칙은 SDK가 스스로 제공한다
# (anthropic-java-core 안의 META-INF/proguard/anthropic-java-core.pro).

# 이름은 그대로 둔다. 사용자가 공유한 오류 기록에 클래스·함수 이름이 그대로 보여야 원인을 찾을 수 있다.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# OpenTelemetry API(SDK가 끌어오는 라이브러리)가 가리키는 컴파일 전용 표시. 실행할 때는 쓰이지 않는다.
-dontwarn com.google.auto.value.AutoValue

# 호출어 엔진(sherpa-onnx)은 네이티브 코드가 클래스·필드를 이름으로 찾는다. 줄이거나 지우면 안 된다.
-keep class com.k2fsa.sherpa.onnx.** { *; }

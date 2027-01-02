#!/bin/bash
# 本地构建脚本：工具链与签名均由环境变量传入，不入库。
set -o pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/toolchain/jdk-21}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/workspace/toolchain/android-sdk}"
GRADLE_BIN="${GRADLE_BIN:-$HOME/workspace/toolchain/gradle-9.6.0/bin/gradle}"
[ -x "$GRADLE_BIN" ] || GRADLE_BIN=./gradlew
ARGS=(:app:assembleMedia3UniversalDebug --console=plain "$@")
[ -n "$PYTHON_EXE" ] && ARGS+=(-PpythonExe="$PYTHON_EXE")
[ -n "$YINGSHICHE_KEYSTORE" ] && ARGS+=(-PyingshicheKeystore="$YINGSHICHE_KEYSTORE")
exec "$GRADLE_BIN" --no-daemon "${ARGS[@]}"

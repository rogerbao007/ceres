#!/bin/sh
export LANG="${LANG:-C.UTF-8}"
export LC_ALL="${LC_ALL:-C.UTF-8}"

_ceres_find_root() {   # $1 起点（文件或目录）→ 打印含 settings.gradle.kts 的祖先目录
  _d=${1:-}
  [ -n "$_d" ] || return 1
  [ -d "$_d" ] || _d=$(dirname "$_d" 2>/dev/null) || return 1
  while :; do
    if [ -f "$_d/settings.gradle.kts" ]; then
      (cd "$_d" 2>/dev/null && pwd) && return 0
      return 1
    fi
    _up=$(dirname "$_d" 2>/dev/null) || return 1
    [ "$_up" = "$_d" ] && return 1     # 到 "/" 或 "." 还没有 → 不是仓库内
    _d="$_up"
  done
}

if [ -z "${CERES_ROOT:-}" ]; then
  _root=$(_ceres_find_root "${0:-}") || _root=""
  if [ -z "$_root" ]; then
    _root=$(_ceres_find_root "${PWD:-}") || _root="${PWD:-}"
  fi
  CERES_ROOT="$_root"
fi
export CERES_ROOT
_TOOLS="$CERES_ROOT/tools"

if [ -x "$_TOOLS/jdk/bin/java" ]; then
  JAVA_HOME="$_TOOLS/jdk"
elif [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
  :                                   # 用调用方给的标准环境
elif command -v java >/dev/null 2>&1; then
  _java=$(command -v java)
  _java=$(readlink -f "$_java" 2>/dev/null || printf '%s' "$_java")
  JAVA_HOME=$(dirname "$(dirname "$_java")")
else
  JAVA_HOME=""
fi
if [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/java" ]; then
  export JAVA_HOME
  CERES_JAVA="$JAVA_HOME/bin/java"
else
  CERES_JAVA=""
  echo "[env] ⚠ 找不到 JDK 17（先装 JDK 17，或在仓库 tools/jdk 放一份 Temurin 17）。" >&2
  echo "[env]   本机原有做法：tools/jdk -> 本机工具链目录；标准环境：export JAVA_HOME=/path/to/jdk-17" >&2
fi
export CERES_JAVA

if [ -x "$_TOOLS/gradle/bin/gradle" ]; then
  GRADLE_BIN="$_TOOLS/gradle/bin/gradle"
elif command -v gradle >/dev/null 2>&1; then
  GRADLE_BIN=$(command -v gradle)
else
  GRADLE_BIN=""
  echo "[env] ⚠ 找不到 Gradle 8.9（仓库没有 tools/gradle，PATH 上也没有 gradle）。" >&2
  echo "[env]   标准环境：装 Gradle 8.9 并放进 PATH；或把 gradle-8.9-bin.zip 解到 tools/gradle。" >&2
fi
export GRADLE_BIN

if [ -d "$_TOOLS/android-sdk/build-tools" ] || [ -d "$_TOOLS/android-sdk/platforms" ]; then
  ANDROID_HOME="$_TOOLS/android-sdk"
elif [ -n "${ANDROID_HOME:-}" ]; then
  :
elif [ -n "${ANDROID_SDK_ROOT:-}" ]; then
  ANDROID_HOME="$ANDROID_SDK_ROOT"
else
  ANDROID_HOME=""
fi
if [ -n "$ANDROID_HOME" ]; then
  export ANDROID_HOME
  export ANDROID_SDK_ROOT="$ANDROID_HOME"
else
  unset ANDROID_HOME
  unset ANDROID_SDK_ROOT
  echo "[env] ⚠ 找不到 Android SDK（compileSdk=35 + build-tools 35.0.0）。" >&2
  echo "[env]   标准环境：export ANDROID_HOME=\$HOME/Android/Sdk（含 platforms/android-35、build-tools/35.0.0）" >&2
fi

if [ -d "$_TOOLS/gradle-home" ]; then
  GRADLE_USER_HOME="$_TOOLS/gradle-home"
  export GRADLE_USER_HOME
fi

CERES_GRADLE_EXTRA=""
_arch=$(uname -m 2>/dev/null || echo unknown)
case "$_arch" in
  aarch64|arm64)
    for _a in "$_TOOLS/android-sdk/build-tools/35.0.0/aapt2" "${ANDROID_HOME:-}/build-tools/35.0.0/aapt2"; do
      [ -n "$_a" ] || continue
      if [ -x "$_a" ]; then
        CERES_GRADLE_EXTRA="-Pandroid.aapt2FromMavenOverride=$_a"
        break
      fi
    done
    if [ -z "$CERES_GRADLE_EXTRA" ]; then
      echo "[env] ⚠ 当前是 aarch64，但没找到可执行的 aapt2（AGP 自带的是 x86_64，会报 exec 失败）。" >&2
      echo "[env]   需要一份 arm64 的 aapt2 放到 \$ANDROID_HOME/build-tools/35.0.0/aapt2（或仓库 tools/android-sdk 下）。" >&2
    fi
    ;;
esac
export CERES_GRADLE_EXTRA

export SKIKO_RENDER_API="${SKIKO_RENDER_API:-SOFTWARE}"

if [ "${CERES_ENV_SHOW:-0}" = "1" ] || [ "${0##*/}" = "env.sh" ]; then
  printf '[env] root=%s\n' "$CERES_ROOT"
  printf '[env] java=%s\n' "${JAVA_HOME:-（未找到）}"
  printf '[env] gradle=%s\n' "${GRADLE_BIN:-（未找到）}"
  printf '[env] sdk=%s\n' "${ANDROID_HOME:-（未找到）}"
  printf '[env] gradle-home=%s\n' "${GRADLE_USER_HOME:-（Gradle 默认）}"
  printf '[env] gradle-extra=%s\n' "${CERES_GRADLE_EXTRA:-（空；x86_64 或未探测到 arm64 aapt2）}"
fi

#!/usr/bin/env bash
# build-apk.sh - 构建 APK（自动补齐环境变量，避免"新装的 JDK 老终端里读不到"）
#
#   tools/build-apk.sh                  # 打 debug APK
#   tools/build-apk.sh --install        # 打并装到已连接的设备
#   tools/build-apk.sh --task :app:assembleRelease
#
# 前置：tools/check-env.sh 全绿；app/libs/engine.aar 已生成（tools/build-engine.sh）。
# 由 tools/build-apk.ps1 转译（Linux 版）。
#
# 内存：本机只有 8G 内存且可用常不足 1G，默认用 --no-daemon、2 个 worker，
# 并用 -Dorg.gradle.jvmargs 覆盖项目 gradle.properties 里的 -Xmx2048m
# （可用 XEHE_GRADLE_JVMARGS 环境变量改，默认 -Xmx1536m）。
# 代理：Gradle 下载依赖须走出口代理；代理参数在运行时从 $https_proxy
# 现场解析（tools/env.sh 里的 xehn_proxy_jvm_opts），密码不落盘。

set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck disable=SC1091
source "$ROOT/tools/env.sh"

TASK=':app:assembleDebug'
INSTALL=0

while [ $# -gt 0 ]; do
    case "$1" in
        --task)    TASK="$2"; shift 2 ;;
        --install) INSTALL=1; shift ;;
        *) echo "未知参数：$1" >&2; exit 2 ;;
    esac
done

[ -n "${JAVA_HOME:-}" ] || { echo 'JAVA_HOME 未设置：先跑 tools/check-env.sh' >&2; exit 1; }
[ -x "$JAVA_HOME/bin/javac" ] || { echo "JAVA_HOME 指向的不是 JDK：$JAVA_HOME" >&2; exit 1; }
export PATH="$JAVA_HOME/bin:$PATH"

AAR="$ROOT/app/libs/engine.aar"
[ -f "$AAR" ] || { echo '缺少 app/libs/engine.aar：先跑 tools/build-engine.sh' >&2; exit 1; }

GRADLEW="$ROOT/gradlew"
[ -x "$GRADLEW" ] || { echo '缺少 gradlew（Gradle Wrapper 没装）' >&2; exit 1; }

cd "$ROOT"
# gradlew 会把 "$@" 放在主类之后传，-D 代理参数到不了 wrapper 自身的 JVM
# （wrapper 下载 Gradle 分发包用的就是这个 JVM），所以代理参数必须经
# GRADLE_OPTS 进启动命令行；同时下面的 -D 参数会由 Gradle 转发给 daemon，
# 供依赖下载（Google Maven / Maven Central）使用。
export GRADLE_OPTS="$(xehn_build_proxy_jvm_opts)"
# 代理参数必须同时进 daemon 的 JVM（org.gradle.jvmargs）：命令行上的 -D 只会
# 变成构建的 system properties，不一定进 daemon JVM；而 Gradle 的依赖下载
# 走 daemon 里的 Apache HttpClient，它解析 hatch-egress-proxy 时同样会先
# 试 IPv6——不带 -Djava.net.preferIPv4Stack=true 时连接会被 reset。
# （见 env.sh 里 xehn_proxy_jvm_opts 的注释。）
# 注意：CLI 的 -Dorg.gradle.jvmargs 会被项目 gradle.properties 里的同名项
# 覆盖（2026-12-07 实测：daemon 只拿到了文件里的 -Xmx1536m）。所以 daemon
# 真正的 JVM 参数以 gradle.properties 为准；XEHE_LOCAL_PROXY=1 时那里的值
# 不含任何凭证（只含 127.0.0.1:8888），可以安全写进文件。
JVMARGS="${XEHE_GRADLE_JVMARGS:--Xmx1536m -Dfile.encoding=UTF-8} $(xehn_build_proxy_jvm_opts)"
# shellcheck disable=SC2046
"$GRADLEW" --console=plain --no-daemon --max-workers="${XEHE_GRADLE_WORKERS:-2}" \
    "-Dorg.gradle.jvmargs=$JVMARGS" \
    $(xehn_build_proxy_jvm_opts) \
    "$TASK" || { echo "gradle $TASK 失败" >&2; exit 1; }

if [ "$INSTALL" -eq 1 ]; then
    # shellcheck disable=SC2046
    "$GRADLEW" --console=plain --no-daemon --max-workers="${XEHE_GRADLE_WORKERS:-2}" \
        "-Dorg.gradle.jvmargs=$JVMARGS" \
        $(xehn_build_proxy_jvm_opts) \
        :app:installDebug || { echo 'installDebug 失败（设备连上了吗？adb devices 看看）' >&2; exit 1; }
fi

APKDIR="$ROOT/app/build/outputs/apk/debug"
if [ -d "$APKDIR" ]; then
    for apk in "$APKDIR"/*.apk; do
        [ -f "$apk" ] && echo "APK: $apk  $(du -m "$apk" | cut -f1) MB"
    done
fi

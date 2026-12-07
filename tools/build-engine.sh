#!/usr/bin/env bash
# build-engine.sh - 把 Go 引擎打成 app/libs/engine.aar
#
#   tools/build-engine.sh [--target android/arm64] [--skip-init] [--skip-test]
#
# 先跑 tools/check-env.sh 确认 JDK / Android SDK / NDK / gomobile 都在。
# 由 tools/build-engine.ps1 转译（Linux 版）；参数与核对逻辑与原版一致。
#
# 关键参数（不要改）：
#   gomobile bind -javapkg=com.xiaohe -target=android/arm64
#     -androidapi=24 -ldflags='-w -s' -tags=cmfa,with_gvisor

set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck disable=SC1091
source "$ROOT/tools/env.sh"

TARGET='android/arm64'
JAVAPKG='com.xiaohe'
ANDROIDAPI=24
SKIP_INIT=0
SKIP_TEST=0

while [ $# -gt 0 ]; do
    case "$1" in
        --target)     TARGET="$2"; shift 2 ;;
        --javapkg)    JAVAPKG="$2"; shift 2 ;;
        --androidapi) ANDROIDAPI="$2"; shift 2 ;;
        --skip-init)  SKIP_INIT=1; shift ;;
        --skip-test)  SKIP_TEST=1; shift ;;
        *) echo "未知参数：$1" >&2; exit 2 ;;
    esac
done

ENGINE="$ROOT/engine"
OUTDIR="$ROOT/app/libs"
OUT="$OUTDIR/engine.aar"

need() { command -v "$1" >/dev/null 2>&1 || { echo "缺少 $1。$2" >&2; exit 1; }; }

need go '装 Go：https://go.dev/dl/'
if ! command -v gomobile >/dev/null 2>&1; then
    echo '正在安装 gomobile / gobind（一次性）...'
    go install golang.org/x/mobile/cmd/gomobile@latest
    go install golang.org/x/mobile/cmd/gobind@latest
    export PATH="$(go env GOPATH)/bin:$PATH"
    need gomobile "gomobile 装好了但不在 PATH 里，请把 $(go env GOPATH)/bin 加进 PATH 后重开终端。"
fi
[ -n "${JAVA_HOME:-}" ] || echo '警告：JAVA_HOME 未设置。gomobile bind 需要 JDK 17+（javac 还要在 PATH 里）。'
command -v javac >/dev/null 2>&1 || echo '警告：PATH 里没有 javac。gomobile 最后一步会以 "javac: executable file not found" 失败。'
[ -n "${ANDROID_HOME:-}" ] || [ -n "${ANDROID_SDK_ROOT:-}" ] || echo '警告：ANDROID_HOME / ANDROID_SDK_ROOT 未设置。gomobile bind 需要 Android SDK。'

mkdir -p "$OUTDIR"

echo "JAVA_TOOL_OPTIONS = ${JAVA_TOOL_OPTIONS:-（未设置）}"

# Psiphon 的 psiphon-tls 在 init 里用反射校验 crypto/tls.ConnectionState 的字段
# 布局，Go 1.27 给它加了一个字段 —— 用 1.27 构建出来的包一 import 就 panic
# （"struct field count mismatch: 18 vs 17"）。引擎因此固定在 go1.26 上构建：
# go.mod 的 go 指令已经是 1.26.3，这里再把工具链钉到 1.26 系列的最新补丁
# （本机没装会自动下载，落在 GOMODCACHE 里，不会污染 PATH 上的最新版 Go）。
# 2026-11-01 实测：本机装的是最新稳定版 go1.27.3，用 go1.26.10 打 aar 一切正常。
export GOTOOLCHAIN="${GOTOOLCHAIN:-go1.26.10}"
echo "GOTOOLCHAIN = $GOTOOLCHAIN"

cd "$ENGINE"

# Go 1.24+ 的 gomobile 要求模块依赖图里有 golang.org/x/mobile，否则直接拒绝：
#   "gomobile bind requires golang.org/x/mobile in the current module"
# 用 tool 指令记进 go.mod，这样 go mod tidy 也不会把它清掉。
if ! grep -q 'golang.org/x/mobile' go.mod; then
    echo '补齐 go.mod 里的 golang.org/x/mobile（一次性）...'
    go get -tool golang.org/x/mobile/cmd/gobind || { echo 'go get -tool golang.org/x/mobile/cmd/gobind 失败' >&2; exit 1; }
fi

if [ "$SKIP_TEST" -eq 0 ]; then
    echo 'go test ./... （打 aar 前先跑引擎自测）'
    go test ./... || { echo 'engine go test 失败，先修好再打 aar' >&2; exit 1; }
else
    echo '已按 --skip-test 跳过 go test（记得在能跑测试的环境补一次）'
fi

if [ "$SKIP_INIT" -eq 0 ]; then
    echo 'gomobile init ...'
    gomobile init
fi

[ -f "$OUT" ] && rm -f "$OUT"
echo "gomobile bind -javapkg=$JAVAPKG -target=$TARGET -> $OUT"
# -ldflags=-w 去掉 DWARF 调试信息：每个 ABI 的 libgojni.so 会从 ~43 MB 降到 ~20 MB。
# APK 里的 .so 是**不压缩存放**的（targetSdk 24+ 的默认），所以这里省多少，APK 就小多少
# （2026-11-01 实测：不 strip 时 APK 145 MB）。只加 -w 不加 -s：保留符号表，
# 原生崩溃的 tombstone 仍然能解析出函数名，正是排查闪退要用的东西。
# **必须带 cmfa tag**：mihomo 的 `listener/sing_tun/server_android.go` 的构建
# 条件是 `android && !cmfa`，它会在建 tun 时读 /data/system/packages.xml 生成
# UID 分应用规则 —— 非 root 必然 permission denied，且返回 error 导致
# 「Start TUN listening error」、数据面完全不存在。
# 带 cmfa 后走 server_notandroid.go 的空实现（buildAndroidRules 直接 return nil），
# 这也是 Clash Meta for Android 的官方做法。
# with_gvisor：mihomo 的 gvisor 栈是**可选编译**的（`//go:build with_gvisor`），
# 不带这个 tag 时 tun 会报 `gVisor is not included in this build`
# （2026-11-13 真机：packages.xml 修好后又卡在这一步）。
# 注意：gomobile 会把 Go 包名当子包追加：-javapkg=com.xiaohe + package engine
# 才等于 Java 的 com.xiaohe.engine。传 com.xiaohe.engine 会得到
# com.xiaohe.engine.engine，Kotlin 侧全部 Unresolved reference。
gomobile bind "-javapkg=$JAVAPKG" "-target=$TARGET" \
    "-androidapi=$ANDROIDAPI" '-ldflags=-w -s' \
    '-tags=cmfa,with_gvisor' \
    -o "$OUT" ./ 2>&1 | sed 's/^/  /' || { echo 'gomobile bind 失败（看上面的报错；缺 SDK/NDK/javac 最常见）' >&2; exit 1; }

[ -f "$OUT" ] || { echo "绑完了但 $OUT 不存在" >&2; exit 1; }

# 静默失败检查：gobind 遇到「按值传结构体」的参数/返回值时会**跳过整个方法**
# 并在生成的 Java 里写一行注释，退出码依然是 0。等 Kotlin 报 Unresolved reference
# 才发现就太晚了，所以这里直接剖开 aar 看方法在不在。
PROBE="$(mktemp -d)"
trap 'rm -rf "$PROBE"' EXIT
unzip -q "$OUT" -d "$PROBE"
CLASSES="$PROBE/classes.jar"
if [ -f "$CLASSES" ]; then
    JP="$PROBE/jp"
    mkdir -p "$JP"
    unzip -q "$CLASSES" -d "$JP"
    IMPL="$(find "$JP" -name 'Engine_.class' | head -n 1)"
    if [ -n "$IMPL" ]; then
        JAVAP="${JAVA_HOME:+$JAVA_HOME/bin/javap}"
        JAVAP="${JAVAP:-javap}"
        SIGS="$("$JAVAP" -classpath "$CLASSES" "$JAVAPKG.engine.Engine_" 2>/dev/null)"
        MISSING_METHODS=""
        for m in connect disconnect statusJSON setTunFD versionString logs setLogSink; do
            echo "$SIGS" | grep -qE "\b${m}\(" || MISSING_METHODS="$MISSING_METHODS $m"
        done
        if [ -n "$MISSING_METHODS" ]; then
            echo "aar 里缺少方法:$MISSING_METHODS。多半是 gobind 因参数/返回值用了结构体而静默跳过 —— 改成基础类型或 JSON。" >&2
            exit 1
        fi
        echo "已核对 Java 方法：$(echo "$SIGS" | grep -c native) 个（含 connect / statusJSON）"
    fi
fi

SIZE_MB="$(du -m "$OUT" | cut -f1)"

# so 体积校验：漏掉 `-ldflags=-w -s` 时 gomobile **退出码依然是 0**，
# 但 libgojni.so 会从 ~91 MB 涨到 ~173 MB（符号表 + DWARF 全留着），
# APK 直接从 94 MB 涨到 176 MB。2026-11-29 就这样白打了一个 52.7 MB 的 aar：
# 手工调 gomobile bind 时忘了带 -ldflags，脚本里的核对一项都没覆盖到体积。
# 这里按 so 定上限，比看 aar 总大小可靠（aar 还受 jni/其它 ABI 影响）。
SO="$(find "$PROBE" -name 'libgojni.so' -exec ls -S {} + 2>/dev/null | head -n 1)"
if [ -n "$SO" ]; then
    SO_MB="$(du -m "$SO" | cut -f1)"
    SO_BYTES="$(stat -c%s "$SO")"
    echo "libgojni.so: $SO_MB MB"
    if [ "$SO_BYTES" -gt 125829120 ]; then
        echo "libgojni.so 有 $SO_MB MB（正常约 91 MB）：多半是漏了 -ldflags=-w -s，gomobile 不会因此报错。请用本脚本构建，不要手工调 gomobile bind。" >&2
        exit 1
    fi
fi

echo "完成：$OUT ($SIZE_MB MB)"
echo '接着： ./gradlew :app:assembleDebug'

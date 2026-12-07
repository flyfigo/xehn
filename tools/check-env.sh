#!/usr/bin/env bash
# check-env.sh - 安卓开发环境体检（可重复运行，只读检查，不安装任何东西）
#
#   tools/check-env.sh
#
# 逐项检查本机是否具备构建 Xehn 安卓版所需的东西，并打印缺失项的安装办法。
# 退出码：0 = 全部就绪，1 = 有缺失。
# 由 tools/check-env.ps1 转译（Linux 版）。

set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck disable=SC1091
[ -f "$ROOT/tools/env.sh" ] && source "$ROOT/tools/env.sh"

OK=0
MISSING=0

section() { echo; echo "== $1 =="; }
pass() { OK=$((OK+1)); echo "  [OK]   $1"; }
fail() { MISSING=$((MISSING+1)); echo "  [缺失] $1"; }
info() { echo "         $1"; }
have() { command -v "$1" >/dev/null 2>&1; }

# ---------------------------------------------------------------------------
section 'Go 工具链（引擎 + gomobile 绑定用）'
# ---------------------------------------------------------------------------
if have go; then
    pass "go: $(go version | sed 's/^go version //')"
    if go tool dist list 2>/dev/null | grep -q 'android/arm64'; then
        pass 'go 支持 android/arm64 交叉编译'
    else
        fail '当前 go 不支持 android/arm64（请用官方安装包）'
    fi
else
    fail 'go 未安装'
    info '装： https://go.dev/dl/   （已验证 go1.27 可用）'
fi
GOBIN_DIR="$(go env GOPATH 2>/dev/null)/bin"
if [ -x "$GOBIN_DIR/gomobile" ]; then
    pass "gomobile: $GOBIN_DIR/gomobile"
    [ -x "$GOBIN_DIR/gobind" ] || fail 'gobind 未安装（gomobile bind 需要它）'
    have gomobile || info "它不在 PATH 里，先临时用： export PATH=\"$GOBIN_DIR:\$PATH\""
else
    fail 'gomobile 未安装（把 Go 引擎打成 .aar 给 Kotlin 用）'
    info '装： go install golang.org/x/mobile/cmd/gomobile@latest'
    info '    go install golang.org/x/mobile/cmd/gobind@latest'
    info '    gomobile init'
fi
if [ -n "${GOPROXY:-}" ] && [[ "$GOPROXY" == *proxy.golang.org* ]]; then
    info 'GOPROXY 指向 proxy.golang.org：若 go install 超时，改用：'
    info '  go env -w GOPROXY=https://goproxy.cn,direct'
fi

# ---------------------------------------------------------------------------
section 'JDK（Gradle / Android Gradle Plugin 用）'
# ---------------------------------------------------------------------------
JDK_HOME="${JAVA_HOME:-}"
if [ -n "$JDK_HOME" ] && [ -x "$JDK_HOME/bin/javac" ]; then
    :
elif have javac; then
    JDK_HOME="$(dirname "$(dirname "$(command -v javac)")")"
else
    for cand in /usr/lib/jvm/* "$HOME"/toolchain/* "$HOME"/.sdkman/candidates/java/*; do
        [ -x "$cand/bin/javac" ] && { JDK_HOME="$cand"; break; }
    done
fi
if [ -n "${JDK_HOME:-}" ] && [ -x "$JDK_HOME/bin/javac" ]; then
    # javac 把 "Picked up JAVA_TOOL_OPTIONS: ..." 写到 stderr 第一行，先滤掉。
    V="$("$JDK_HOME/bin/javac" -version 2>&1 | grep -v 'Picked up' | head -n 1)"
    pass "javac: $V"
    MAJOR="$(echo "$V" | grep -oE '[0-9]+' | head -n 1)"
    if [ -z "${JAVA_HOME:-}" ]; then
        fail 'JAVA_HOME 没设置（有 javac 但 sdkmanager/Gradle 找不到它）'
        info "设一下： export JAVA_HOME=\"$JDK_HOME\""
    else
        info "JAVA_HOME = $JAVA_HOME"
    fi
    if [ "${MAJOR:-0}" -gt 0 ] && [ "$MAJOR" -lt 17 ]; then
        fail "JDK 版本太低（$MAJOR）：AGP 8.x 要求 17+"
    fi
else
    fail 'JDK 未安装（某个软件自带的 JRE 不计入）'
    info '装 Temurin 17： https://adoptium.net/temurin/releases/?version=17'
    info '或 apt： sudo apt-get install -y openjdk-17-jdk'
    info '装完确认 JAVA_HOME 指向 JDK 根目录（不是 bin）。'
fi

# ---------------------------------------------------------------------------
section 'Android SDK'
# ---------------------------------------------------------------------------
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ]; then
    for p in "$HOME/Android/Sdk" "$HOME/android-sdk" /opt/android-sdk; do
        [ -d "$p" ] && { SDK="$p"; break; }
    done
fi
if [ -n "${SDK:-}" ] && [ -d "$SDK" ]; then
    pass "ANDROID_HOME = $SDK"
    for part in 'platform-tools/adb' 'cmdline-tools/latest/bin/sdkmanager' 'build-tools' 'platforms' 'ndk'; do
        if [ -e "$SDK/$part" ]; then pass "SDK 组件存在: $part"; else fail "SDK 组件缺失: $part"; fi
    done
else
    fail 'Android SDK 未安装（ANDROID_HOME 未设置，常见路径下也没有）'
    info '只装命令行工具即可，不必装 Android Studio：'
    info '  https://developer.android.com/studio#command-line-tools-only'
    info '  解压到 ~/android-sdk/cmdline-tools/latest/ 后执行：'
    info '  sdkmanager "platform-tools" "platforms;android-35" "build-tools;35.0.0" "ndk;30.0.16248370"'
    info '  （本机出口代理须给 sdkmanager 传 JVM 代理参数，见 tools/env.sh 里的 xehn_proxy_jvm_opts）'
fi

# ---------------------------------------------------------------------------
section 'Android NDK（gomobile 交叉编译原生库）'
# ---------------------------------------------------------------------------
NDK="${ANDROID_NDK_HOME:-}"
if [ -z "$NDK" ] && [ -n "${SDK:-}" ] && [ -d "$SDK/ndk" ]; then
    NDK="$(ls -d "$SDK"/ndk/*/ 2>/dev/null | sort -V | tail -n 1)"
    NDK="${NDK%/}"
fi
if [ -n "${NDK:-}" ] && [ -d "$NDK" ]; then
    pass "NDK = $NDK"
    [ -z "${ANDROID_NDK_HOME:-}" ] && info "建议固定： export ANDROID_NDK_HOME=\"$NDK\""
else
    fail 'Android NDK 未安装'
    info '装： sdkmanager "ndk;30.0.16248370"'
    info '    export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/30.0.16248370"'
fi

# ---------------------------------------------------------------------------
section 'Gradle / 构建缓存'
# ---------------------------------------------------------------------------
if have gradle; then
    pass "系统 gradle: $(gradle -v 2>&1 | grep -m1 Gradle)"
else
    info '系统无 gradle：项目用 Gradle Wrapper（gradlew），首次运行会自动下载，属正常。'
    info '本机 wrapper 走腾讯镜像（gradle-wrapper.properties），下载须走出口代理。'
fi
if [ -f "$ROOT/gradle/wrapper/gradle-wrapper.jar" ]; then
    pass 'gradle-wrapper.jar 已就位'
else
    fail '缺 gradle-wrapper.jar（二进制文件，需 gradle wrapper 生成或在 Android Studio 同步一次）'
fi

# ---------------------------------------------------------------------------
section '设备 / 调试'
# ---------------------------------------------------------------------------
if [ -n "${SDK:-}" ] && [ -x "$SDK/platform-tools/adb" ]; then
    DEVS="$("$SDK/platform-tools/adb" devices 2>&1 | tr '\n' ' ')"
    info "$DEVS"
    if echo "$DEVS" | grep -qE 'device($| )|\tdevice'; then
        pass '有已连接的安卓设备/模拟器'
    else
        info '暂无设备：接手机开 USB 调试，或建模拟器'
    fi
else
    fail 'adb 不可用（随 platform-tools 安装）'
fi

# ---------------------------------------------------------------------------
echo
echo "合计：$OK 项就绪，$MISSING 项缺失。"
if [ "$MISSING" -gt 0 ]; then
    echo '装齐后重新运行本脚本确认。'
    exit 1
fi
exit 0

# env.sh - Xehn 安卓构建环境变量（Linux 版）
#
#   source tools/env.sh
#
# 只设置环境变量，不安装任何东西。可重复 source。
# 工具链安装位置（由 Agent A 在 2026-12-07 搭好）：
#   Go 1.27.4        ~/toolchain/go
#   JDK 17           ~/toolchain/jdk-17
#   Android SDK      ~/android-sdk   (cmdline-tools + platform 35 +
#                                     build-tools 35.0.0 + NDK 30.0.16248370)
#
# 代理：本机出口走带认证的 HTTP 代理（见 $https_proxy 环境变量）。
# Java/Gradle 不读 http_proxy 环境变量，所以需要时由各构建脚本在运行时
# 从 $https_proxy 现场解析出 -Dhttp.proxyHost/-Dhttps.proxyUser 等参数
# （见下面的 xehn_proxy_jvm_opts），密码绝不写进任何文件。

# --- 工具链根目录（如装在别处，改这里即可） ---
export XEHE_GO_HOME="${XEHE_GO_HOME:-$HOME/toolchain/go}"
export XEHE_JDK_HOME="${XEHE_JDK_HOME:-$HOME/toolchain/jdk-17}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$ANDROID_HOME}"

# NDK：取 SDK 下 ndk/ 里版本号最大的那个；找不到就留空由脚本报错。
if [ -z "${ANDROID_NDK_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk" ]; then
    ANDROID_NDK_HOME="$(ls -d "$ANDROID_HOME"/ndk/*/ 2>/dev/null | sort -V | tail -n 1)"
    ANDROID_NDK_HOME="${ANDROID_NDK_HOME%/}"
    export ANDROID_NDK_HOME
fi
export JAVA_HOME="${JAVA_HOME:-$XEHE_JDK_HOME}"

# --- PATH：Go / JDK / SDK cmdline-tools / platform-tools / GOPATH bin ---
export GOPATH="${GOPATH:-$HOME/go}"
export GOBIN="${GOBIN:-$GOPATH/bin}"
export PATH="$XEHE_GO_HOME/bin:$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$GOBIN:$PATH"

# --- Go 构建临时目录：/tmp 只有 512M tmpfs，引擎编译会写爆 ---
# go test / gomobile bind 的 $WORK 默认在 $TMPDIR（即 /tmp）下，
# 2026-12-07 首跑即因此失败（no space left on device）。改到磁盘上。
export GOTMPDIR="${GOTMPDIR:-$HOME/.cache/go-tmp}"
export GOCACHE="${GOCACHE:-$HOME/.cache/go-build}"
mkdir -p "$GOTMPDIR" "$GOCACHE" 2>/dev/null

# --- Go 引擎必须用 go1.26 构建（见 tools/build-engine.sh 注释） ---
# go.mod 的 go 指令是 1.26.3；这里把工具链钉到 1.26 系列最新补丁。
# 本机没装时 go 会自动下载，落在 GOMODCACHE，不污染 PATH 上的 Go 1.27。
export GOTOOLCHAIN="${GOTOOLCHAIN:-go1.26.10}"

# gomobile 会把 Go 符号的 doc 注释抄进生成的 Java；javac 默认按系统
# 编码解码源码，注释里的非 ASCII 字节会报 "unmappable character"。
# 只能靠 JAVA_TOOL_OPTIONS 让 JVM 默认字符集变成 UTF-8。
# -Djava.net.preferIPv4Stack=true：本机 JVM 的 TCP 会被运行时沙箱拦截，
# 且 hatch-egress-proxy 优先解析到 IPv6，走 IPv6 时 Java 的隧道解析
# （sdkmanager / Gradle HttpClient）会断。强制 IPv4 后直连出口代理可通。
# 注意：JAVA_TOOL_OPTIONS 会被每个 JVM（包括 Gradle daemon）在启动时读取，
# 这正是我们需要的——daemon 的 JVM 参数只能经 gradle.properties 传，而
# Gradle 会把 -Dhttps.proxyHost 等代理属性从 daemon 启动参数里剥掉，
# 只留 -Xmx 之类；所以 IPv4 标志必须走这里，代理属性走命令行 -D。
if [ -z "${JAVA_TOOL_OPTIONS:-}" ]; then
    export JAVA_TOOL_OPTIONS='-Dfile.encoding=UTF-8 -Djava.net.preferIPv4Stack=true'
fi

# --- 内存紧张时的 Gradle 默认（本机 8G 内存、可用常不足 1G） ---
# 项目 gradle.properties 里是 -Xmx2048m；构建脚本会在命令行用
# -Dorg.gradle.jvmargs 覆盖（见 build-apk.sh），这里只记默认值。
export XEHE_GRADLE_JVMARGS="${XEHE_GRADLE_JVMARGS:--Xmx1536m -Dfile.encoding=UTF-8}"
export XEHE_GRADLE_WORKERS="${XEHE_GRADLE_WORKERS:-2}"

# --- 本地无认证中转代理（见 ~/toolchain/egress-proxy.py） ---
# 解决两件事：1) JVM 工具走 IPv6 出口代理会断（见 xehn_proxy_jvm_opts 的
# 注释）；2) Gradle daemon 的 JVM 参数只能写进 gradle.properties 文件，
# 而出口代理的密码绝不能落盘。中转代理在内存里持有凭证，daemon 只需
# 127.0.0.1:8888 + preferIPv4Stack，不含任何凭证，可安全写进文件。
# 用法：先起  python3 ~/toolchain/egress-proxy.py --port 8888
# 再设   export XEHE_LOCAL_PROXY=1
xehn_local_proxy_jvm_opts() {
    local port="${XEHE_LOCAL_PROXY_PORT:-8888}"
    echo "-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=$port -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=$port -Djava.net.preferIPv4Stack=true"
}

# 构建脚本按需选用：XEHE_LOCAL_PROXY=1 时走本地中转，否则直连出口代理。
xehn_build_proxy_jvm_opts() {
    if [ "${XEHE_LOCAL_PROXY:-0}" = "1" ]; then
        xehn_local_proxy_jvm_opts
    else
        xehn_proxy_jvm_opts
    fi
}
# 用法：gradlew $(xehn_proxy_jvm_opts) ... / sdkmanager 的 SDKMANAGER_OPTS
# 无代理环境变量时输出为空，构建脚本照常工作。
xehn_proxy_jvm_opts() {
    python3 -c "
import os
from urllib.parse import urlparse
u = urlparse(os.environ.get('https_proxy') or os.environ.get('HTTPS_PROXY') or '')
if not u.hostname:
    raise SystemExit
opts = [
    '-Dhttps.proxyHost=' + u.hostname,
    '-Dhttps.proxyPort=' + str(u.port or 3128),
    '-Dhttp.proxyHost=' + u.hostname,
    '-Dhttp.proxyPort=' + str(u.port or 3128),
]
if u.username:
    opts += ['-Dhttps.proxyUser=' + u.username, '-Dhttp.proxyUser=' + u.username]
if u.password:
    opts += ['-Dhttps.proxyPassword=' + u.password, '-Dhttp.proxyPassword=' + u.password]
opts += ['-Djdk.http.auth.tunneling.disabledSchemes=', '-Djdk.http.auth.proxying.disabledSchemes=']
# 关键：hatch-egress-proxy 优先解析到 IPv6（fd8b:4f84:7d32:99::1），Java 默认走
# IPv6 连代理时，CONNECT 响应进不了 HttpURLConnection 的隧道解析
# （doTunneling0 里 StringTokenizer.nextToken 抛 NoSuchElementException），
# 而 IPv4 通道完全正常。2026-12-07 实测：不加此项 Java HTTPS 全灭，
# 加上后 sdkmanager / Gradle 均通。curl/Python 不受影响（会自动回落 IPv4）。
opts += ['-Djava.net.preferIPv4Stack=true']
print(' '.join(opts))
" 2>/dev/null
}

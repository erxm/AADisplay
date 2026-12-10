#!/usr/bin/env bash
# AADisplay 标准测试脚本（Git Bash / Windows）
#
# 目标：把重复的路径查找、设备等待、端口转发、DHU 启动、日志采集固定下来。
# 不自动做的事：切换投屏路线、打开 Android Auto 车机服务器、改 dpi/分辨率、
# 启动 MainActivity / 停止模块 App、读取屏幕内容。这些仍由测试人按文档手动完成。
# 例外：dhu-aap 会启动 debug 专用 AapUsbAttachActivity 来建立 AAP 会话，不会改路线。
#
# 用法：
#   scripts/aad-test.sh doctor
#   scripts/aad-test.sh build
#   scripts/aad-test.sh install
#   scripts/aad-test.sh reboot
#   scripts/aad-test.sh wait-boot
#   scripts/aad-test.sh check
#   scripts/aad-test.sh dhu-aap
#   scripts/aad-test.sh dhu-legacy
#   scripts/aad-test.sh keytest
#   scripts/aad-test.sh log-start
#   scripts/aad-test.sh log-stop
#   scripts/aad-test.sh status
#   scripts/aad-test.sh cleanup
#
# 可覆盖的环境变量：
#   SERIAL=<设备序列号>      多设备时必填
#   PROXY_HOST=127.0.0.1     Gradle 代理主机
#   PROXY_PORT=7890          Gradle 代理端口
#   HOST_PORT=15277          adb forward 的宿主端口
#   AAP_TCP_PORT=5278        调试 AAP 的服务端 TCP 端口
#   TEST_ENV=bench|real      台架(DHU) / 真实车机环境；写入日志头部
#   TEST_NOTES=<说明>        本次测试备注；写入日志头部
#   DHU_EXE=<路径>           指定 DHU 可执行文件
#   DHU_INI=<路径>           指定 headunit.ini

set -u

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PKG="io.github.nitsuya.aa.display"
AAP_ACTIVITY="$PKG/.aap.AapUsbAttachActivity"
APK_DIR="$REPO_ROOT/aa-display/build/outputs/apk/debug"
LOG_DIR="$REPO_ROOT/_test-logs"
HOST_PORT="${HOST_PORT:-15277}"
AAP_TCP_PORT="${AAP_TCP_PORT:-5278}"
PROXY_HOST="${PROXY_HOST:-127.0.0.1}"
PROXY_PORT="${PROXY_PORT:-7890}"
# bench = DHU/台架；real = 真实车机/真实按键。日志头部会记录，便于区分验证结论。
TEST_ENV="${TEST_ENV:-bench}"
TEST_NOTES="${TEST_NOTES:-}"
LOG_PID_FILE="$LOG_DIR/logcat.pid"
LOG_FILE="$LOG_DIR/keytest.log"

say()  { printf '%s\n' "$*"; }
warn() { printf '[WARN] %s\n' "$*" >&2; }
die()  { printf '[ERROR] %s\n' "$*" >&2; exit 1; }

adb_cmd() {
    MSYS_NO_PATHCONV=1 adb "$@"
}

need_adb() {
    command -v adb >/dev/null 2>&1 || die "adb 不在 PATH 中"
}

pick_serial() {
    need_adb
    if [ -n "${SERIAL:-}" ]; then
        echo "$SERIAL"
        return
    fi
    local devices
    devices="$(adb devices | awk 'NR > 1 && $2 == "device" { print $1 }')"
    local count
    count="$(printf '%s\n' "$devices" | sed '/^$/d' | wc -l | tr -d ' ')"
    if [ "$count" -eq 1 ]; then
        printf '%s\n' "$devices"
        return
    fi
    if [ "$count" -eq 0 ]; then
        die "没有在线设备；先执行 adb devices"
    fi
    printf '%s\n' "$devices" >&2
    die "在线设备超过一个，请设置 SERIAL=<序列号>"
}

ADB_SERIAL=""

init_serial() {
    ADB_SERIAL="$(pick_serial)"
}

sh_dev() {
    adb_cmd -s "$ADB_SERIAL" shell "$@"
}

pick_apk() {
    ls -1t "$APK_DIR"/aa-display-*.apk 2>/dev/null | head -n 1
}

pick_dhu() {
    if [ -n "${DHU_EXE:-}" ]; then
        [ -f "$DHU_EXE" ] || die "DHU_EXE 不存在：$DHU_EXE"
        echo "$DHU_EXE"
        return
    fi
    local candidates=()
    local sdk
    for sdk in "${ANDROID_SDK_ROOT:-}" "${ANDROID_HOME:-}" \
        "C:/Users/${USERNAME:-$USER}/AppData/Local/Android/Sdk" \
        "D:/Users/${USERNAME:-$USER}/AppData/Local/Android/Sdk"; do
        [ -n "$sdk" ] && candidates+=("$sdk/extras/google/auto/desktop-head-unit.exe")
    done
    candidates+=(
        "C:/Users/${USERNAME:-$USER}/AppData/Local/Android/Sdk/extras/google/auto/desktop-head-unit.exe"
        "D:/Tools/desktop-head-unit.exe"
    )
    local candidate
    for candidate in "${candidates[@]}"; do
        if [ -f "$candidate" ]; then
            echo "$candidate"
            return
        fi
    done
    die "找不到 desktop-head-unit.exe；设置 DHU_EXE=<路径>"
}

pick_dhu_ini() {
    if [ -n "${DHU_INI:-}" ]; then
        [ -f "$DHU_INI" ] || die "DHU_INI 不存在：$DHU_INI"
        echo "$DHU_INI"
        return
    fi
    local ini="${HOME:-C:/Users/${USERNAME:-$USER}}/.android/headunit.ini"
    if [ -f "$ini" ]; then
        echo "$ini"
        return
    fi
    echo ""
}

dhu_resolution() {
    local ini
    ini="$(pick_dhu_ini)"
    [ -n "$ini" ] || { echo "unknown"; return; }
    awk -F= '/^[[:space:]]*resolution[[:space:]]*=/{gsub(/[[:space:]]/,"",$2); print $2; exit}' "$ini"
}

start_dhu() {
    local exe ini resolution workdir
    exe="$(pick_dhu)"
    ini="$(pick_dhu_ini)"
    resolution="$(dhu_resolution)"
    workdir="$(cygpath -w "$(dirname "$exe")" 2>/dev/null || dirname "$exe")"
    say "DHU: $exe"
    [ -n "$ini" ] && say "ini: $ini (${resolution})"
    powershell -NoProfile -Command "Start-Process -FilePath '$exe' -ArgumentList '--adb=$HOST_PORT' -WorkingDirectory '$workdir'" || \
        die "启动 DHU 失败"
}

route_value() {
    sh_dev "run-as $PKG grep -o '<string name=\"AapRoute\">[^<]*' shared_prefs/aadisplay_config.xml" 2>/dev/null |
        sed 's/.*>//' | tr -d '\r' | head -n 1
}

require_aap_route() {
    local route
    route="$(route_value)"
    if [ "$route" != "aap" ]; then
        warn "当前 AapRoute=${route:-unknown}，按键桥接只在 AAP 路线生效。"
        warn "请先在 AAD 主界面把「投屏路线」切到 AAP，再重跑本命令。"
        exit 2
    fi
}

check_aap_listener() {
    sh_dev "cat /proc/net/unix | grep -i aadisplay_hu" 2>/dev/null | grep -q aadisplay_hu || {
        die "没有 aadisplay_hu localabstract 监听；先执行 dhu-aap 或检查 AAP 服务"
    }
}

check_legacy_server() {
    sh_dev "netstat -an | grep ':5277 '" 2>/dev/null | grep -q ':5277 ' || {
        die "设备上没有 5277 监听；请手动打开 Android Auto 车机服务器后重试（legacy 路线）"
    }
}

cmd_doctor() {
    init_serial
    say "设备: $ADB_SERIAL"
    adb_cmd -s "$ADB_SERIAL" get-state
    say "仓库: $REPO_ROOT"
    say "环境: TEST_ENV=$TEST_ENV（bench=DHU/台架，real=真实车机）"
    say "APK : $(pick_apk || true)"
    say "DHU : $(pick_dhu || true)"
    say "ini : $(pick_dhu_ini || true) [$(dhu_resolution)]"
    say "route: $(route_value || true)"
    if command -v powershell >/dev/null 2>&1; then
        say "powershell: ok"
    else
        warn "powershell 不可用，DHU 启动会失败"
    fi
}

cmd_build() {
    cd "$REPO_ROOT" || die "无法进入仓库：$REPO_ROOT"
    ./gradlew :aa-display:assembleDebug \
        -Dhttp.proxyHost="$PROXY_HOST" -Dhttp.proxyPort="$PROXY_PORT" \
        -Dhttps.proxyHost="$PROXY_HOST" -Dhttps.proxyPort="$PROXY_PORT" \
        --console=plain
    say "APK: $(pick_apk)"
}

cmd_install() {
    init_serial
    local apk
    apk="$(pick_apk)" || die "没有 debug APK；先执行 build"
    [ -n "$apk" ] || die "没有 debug APK；先执行 build"
    say "安装: $apk"
    adb_cmd -s "$ADB_SERIAL" install -r "$apk"
    adb_cmd -s "$ADB_SERIAL" shell dumpsys package "$PKG" 2>/dev/null |
        grep -E "versionName|versionCode|lastUpdateTime" | head -n 3
}

cmd_wait_boot() {
    init_serial
    local i
    for i in $(seq 1 90); do
        if [ "$(sh_dev getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
            say "boot_completed"
            return
        fi
        sleep 5
    done
    die "等待开机超时"
}

cmd_reboot() {
    init_serial
    adb_cmd -s "$ADB_SERIAL" reboot
    say "已发送重启。重启后先执行：scripts/aad-test.sh wait-boot"
    say "提醒：legacy 路线连接 DHU 前，需要手动打开 Android Auto 车机服务器；"
    say "      AAP 路线用 localabstract，不依赖 5277。"
}

cmd_check() {
    init_serial
    say "== 版本 =="
    adb_cmd -s "$ADB_SERIAL" shell dumpsys package "$PKG" 2>/dev/null |
        grep -E "versionName|versionCode|lastUpdateTime" | head -n 3
    say "== 路线 =="
    say "AapRoute=$(route_value)"
    say "== 输入桥接 =="
    local bridge_log
    bridge_log="$(adb_cmd -s "$ADB_SERIAL" logcat -d -s AAD_InputBridge 2>/dev/null | tail -n 5 || true)"
    if [ -n "$bridge_log" ]; then
        printf '%s\n' "$bridge_log"
    else
        warn "logcat 中没有 AAD_InputBridge 记录（可能日志已轮转；模块更新后必须重启）"
    fi
    say "== AAP 服务 =="
    adb_cmd -s "$ADB_SERIAL" shell "dumpsys activity services $PKG" 2>/dev/null |
        grep -E "ServiceRecord|isForeground|startRequested" | head -n 6
}

cmd_dhu_aap() {
    init_serial
    require_aap_route
    adb_cmd -s "$ADB_SERIAL" forward "tcp:$HOST_PORT" localabstract:aadisplay_hu
    say "forward: tcp:$HOST_PORT -> localabstract:aadisplay_hu"
    adb_cmd -s "$ADB_SERIAL" shell am start -n "$AAP_ACTIVITY" --ei aap_tcp_port "$AAP_TCP_PORT"
    sleep 3
    check_aap_listener || die "AAP localabstract 未就绪"
    start_dhu
    say "AAP DHU 已启动。先确认画面，再按测试步骤操作按键。"
}

cmd_dhu_legacy() {
    init_serial
    check_legacy_server
    adb_cmd -s "$ADB_SERIAL" forward "tcp:$HOST_PORT" tcp:5277
    say "forward: tcp:$HOST_PORT -> tcp:5277"
    start_dhu
    say "Legacy DHU 已启动。"
}

cmd_log_start() {
    init_serial
    local scenario="${1:-generic}"
    local real_required="${2:-unknown}"
    mkdir -p "$LOG_DIR"
    {
        echo "# AADisplay test log"
        echo "# time=$(date -Iseconds 2>/dev/null || date)"
        echo "# serial=$ADB_SERIAL"
        echo "# test_env=$TEST_ENV"
        echo "# scenario=$scenario"
        echo "# real_device_required=$real_required"
        echo "# apk=$(pick_apk 2>/dev/null || echo missing)"
        echo "# route=$(route_value 2>/dev/null || echo unknown)"
        echo "# dhu_resolution=$(dhu_resolution 2>/dev/null || echo unknown)"
        echo "# notes=${TEST_NOTES:-none}"
        echo "# tags=AAD_InputBridge,MIUIInput,AAD_AapEgress,CoreManagerService"
        if [ "$TEST_ENV" = "bench" ] && [ "$real_required" = "yes" ]; then
            echo "# limitation=bench/DHU cannot verify real car key semantics"
        fi
        echo "# --- logcat ---"
    } > "$LOG_FILE"
    adb_cmd -s "$ADB_SERIAL" logcat -c
    MSYS_NO_PATHCONV=1 nohup adb -s "$ADB_SERIAL" logcat -v time \
        -s AAD_InputBridge MIUIInput AAD_AapEgress CoreManagerService \
        >> "$LOG_FILE" 2>&1 &
    echo $! > "$LOG_PID_FILE"
    say "环境: TEST_ENV=$TEST_ENV real_device_required=$real_required"
    say "日志: $LOG_FILE"
    say "PID : $(cat "$LOG_PID_FILE")"
}

cmd_log_stop() {
    if [ -f "$LOG_PID_FILE" ]; then
        kill "$(cat "$LOG_PID_FILE")" 2>/dev/null || true
        rm -f "$LOG_PID_FILE"
        say "日志采集已停止"
    else
        say "没有正在采集的日志"
    fi
}

cmd_keytest() {
    cmd_log_start car_key yes
    say ""
    if [ "$TEST_ENV" = "bench" ]; then
        say "注意：当前 TEST_ENV=bench。台架/DHU 只能验证系统注入路径和日志，"
        say "      真实车机六个按键的语义必须在 TEST_ENV=real 下复测。"
        say ""
    fi
    say "请确认："
    say "  1. AapRoute=aap，且 AAP 虚拟屏正在投屏；"
    say "  2. 车机按键可用。"
    say "然后按顺序按：左旋 → 右旋 → 上 → 下 → 菜单 → 返回，每键间隔 1 秒以上。"
    say ""
    read -r -p "按完后回车，脚本会停止采集并打印结果..." _ || true
    cmd_log_stop
    {
        echo "# --- summary ---"
        echo "# key_sequence=left_rotate,right_rotate,up,down,menu,back"
        echo "# test_env=$TEST_ENV"
        echo "# real_device_required=yes"
        if [ "$TEST_ENV" = "bench" ]; then
            echo "# bench_limitation=car key semantics require TEST_ENV=real"
        fi
    } >> "$LOG_FILE"
    say ""
    say "== AAD_InputBridge =="
    grep -E "AAD_InputBridge" "$LOG_FILE" | tail -n 80 || true
    say ""
    say "== MIUIInput 注入 =="
    grep -E "Input key event injection|keyCode" "$LOG_FILE" | tail -n 80 || true
}

cmd_status() {
    init_serial
    say "== devices =="
    adb devices
    say "== env =="
    say "TEST_ENV=$TEST_ENV"
    say "== route =="
    say "AapRoute=$(route_value)"
    say "== forwards =="
    adb_cmd -s "$ADB_SERIAL" forward --list
    say "== DHU process =="
    powershell -NoProfile -Command "Get-Process desktop-head-unit -ErrorAction SilentlyContinue | Select-Object Id,MainWindowTitle | Format-Table -AutoSize" 2>/dev/null || true
}

cmd_cleanup() {
    init_serial
    cmd_log_stop
    adb_cmd -s "$ADB_SERIAL" forward --remove "tcp:$HOST_PORT" 2>/dev/null || true
    powershell -NoProfile -Command "Get-Process desktop-head-unit -ErrorAction SilentlyContinue | Stop-Process" 2>/dev/null || true
    say "已停止日志、移除 forward、关闭 DHU。未停止模块 App。"
}

usage() {
    sed -n '2,/^set -u$/p' "$0" | sed '$d' | sed 's/^# \{0,1\}//'
}

main() {
    local cmd="${1:-help}"
    case "$cmd" in
        doctor)      cmd_doctor ;;
        build)       cmd_build ;;
        install)     cmd_install ;;
        reboot)      cmd_reboot ;;
        wait-boot)   cmd_wait_boot ;;
        check)       cmd_check ;;
        dhu-aap)     cmd_dhu_aap ;;
        dhu-legacy)  cmd_dhu_legacy ;;
        log-start)   cmd_log_start "${2:-generic}" "${3:-unknown}" ;;
        log-stop)    cmd_log_stop ;;
        keytest)     cmd_keytest ;;
        status)      cmd_status ;;
        cleanup)     cmd_cleanup ;;
        help|-h|--help) usage ;;
        *) die "未知命令：$cmd（执行 scripts/aad-test.sh help）" ;;
    esac
}

main "$@"

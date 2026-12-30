#!/bin/bash
# BHBox 插件构建脚本（聚合 Gradle 工程）
#
# 目录结构：
#   BHBox/bhbox-plugin/       ← 聚合 Gradle 工程（本脚本所在处，settings.gradle 自动扫描插件）
#   BHBox/apk/plugins/        ← 插件 APK 输出

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
APK_DIR="$ROOT_DIR/apk"
PLUGIN_APK_DIR="$APK_DIR/plugins"
PUSH_DIR="/sdcard/宝盒/apk"

# 优先使用项目指定的 JDK 17（见 .sdkmanrc）
if [ -d "$HOME/.sdkman/candidates/java/17.0.15-zulu" ]; then
    export JAVA_HOME="$HOME/.sdkman/candidates/java/17.0.15-zulu"
else
    export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
fi
echo "使用 JDK: $JAVA_HOME"

# 构建类型（release / debug），可通过 [t] 切换
BUILD_TYPE="release"

cd "$SCRIPT_DIR"

# 扫描插件目录（与 settings.gradle 的自动扫描规则一致）
PLUGIN_NAMES=()
for d in "$SCRIPT_DIR"/bhbox-plugin-*; do
    [ -d "$d" ] || continue
    base="$(basename "$d")"
    name="${base#bhbox-plugin-}"
    [ -f "$d/app/build.gradle" ] || continue
    PLUGIN_NAMES+=("$name")
done

show_menu() {
    echo ""
    echo " ============================"
    echo " *    BHBox 插件构建工具     *"
    echo " *  Build Type: $BUILD_TYPE"
    echo " ============================  （聚合工程，输出到 apk/plugins/）"
    echo ""
    local opt=1
    for name in "${PLUGIN_NAMES[@]}"; do
        echo " [$opt] 插件 - $name ($BUILD_TYPE)"
        ((opt++))
    done
    echo " [a] 全部插件 ($BUILD_TYPE)"
    echo " [t] Toggle Debug/Release"
    echo " [p] 推送到手机"
    echo " [c] 断开所有手机 (adb kill-server)"
    echo " [d] 连接 Redmi Note 11T Pro (192.168.123.33)"
    echo " [e] 连接 OnePlus Ace 6 (192.168.123.200)"
    echo " [0] 退出"
    echo ""
}

while true; do
    show_menu
    read -p "请选择构建项（可多选，空格分隔，如 1 3）: " input

    BUILD_ALL_PLUGINS=0

    # 先处理退出 / 推送 / 切换构建类型
    for c in $input; do
        case $c in
            0) echo "退出。"; exit 0 ;;
            t)
                if [ "$BUILD_TYPE" = "release" ]; then BUILD_TYPE="debug"; else BUILD_TYPE="release"; fi
                continue 2
                ;;
            c)
                echo ""
                echo "==> adb kill-server，断开所有设备..."
                adb kill-server
                echo "==> 已断开。"
                continue 2
                ;;
            d)
                echo ""
                echo "==> 断开所有已连接设备..."
                adb disconnect > /dev/null 2>&1
                echo "==> 连接 Redmi Note 11T Pro (192.168.123.33)..."
                adb connect 192.168.123.33
                continue 2
                ;;
            e)
                echo ""
                echo "==> 断开所有已连接设备..."
                adb disconnect > /dev/null 2>&1
                echo "==> 连接 OnePlus Ace 6 (192.168.123.200)..."
                adb connect 192.168.123.200
                continue 2
                ;;
            p)
                echo ""
                echo " 推送到 $PUSH_DIR/ ？"
                push_menu=""
                opt=1
                for name in "${PLUGIN_NAMES[@]}"; do
                    push_menu="$push_menu   [$opt] $name"
                    ((opt++))
                done
                echo "$push_menu   [a] 全部插件   [0] 返回"
                read -p "选择: " push_input
                PUSH_PLUGIN_PICKS=()
                for pc in $push_input; do
                    [ "$pc" = "0" ] && continue 2
                    if [[ "$pc" =~ ^[0-9]+$ ]] && [ "$pc" -ge 1 ]; then
                        idx=$((pc - 1))
                        if [ "$idx" -lt "${#PLUGIN_NAMES[@]}" ]; then
                            PUSH_PLUGIN_PICKS+=("${PLUGIN_NAMES[$idx]}")
                        fi
                    fi
                    [ "$pc" = "a" ] && PUSH_PLUGIN_PICKS=("${PLUGIN_NAMES[@]}")
                done
                echo "==> 推送到 $PUSH_DIR/ ..."
                adb shell mkdir -p "$PUSH_DIR/"
                for pname in "${PUSH_PLUGIN_PICKS[@]}"; do
                    if [ -f "$PLUGIN_APK_DIR/$pname.apk" ]; then
                        adb push "$PLUGIN_APK_DIR/$pname.apk" "$PUSH_DIR/"
                    else
                        echo "警告：$pname.apk 不存在，跳过"
                    fi
                done
                echo "==> 推送完成。"
                echo ""
                read -p "按回车键返回菜单..."
                continue
                ;;
        esac
    done

    # 插件数字选项
    PLUGIN_PICKS=()
    for c in $input; do
        case $c in
            a) BUILD_ALL_PLUGINS=1 ;;
        esac
        if [[ "$c" =~ ^[0-9]+$ ]] && [ "$c" -ge 1 ]; then
            idx=$((c - 1))
            if [ "$idx" -lt "${#PLUGIN_NAMES[@]}" ]; then
                PLUGIN_PICKS+=("${PLUGIN_NAMES[$idx]}")
            fi
        fi
    done

    [ "$BUILD_ALL_PLUGINS" = "1" ] && PLUGIN_PICKS=("${PLUGIN_NAMES[@]}")

    if [ ${#PLUGIN_PICKS[@]} -eq 0 ]; then
        echo "未选择任何构建项。"
        continue
    fi

    mkdir -p "$PLUGIN_APK_DIR"

    # ═══════════════════════════════════════════════════════════
    #  清理旧 APK
    # ═══════════════════════════════════════════════════════════
    echo ""
    echo "==> 清理旧 APK..."
    for pname in "${PLUGIN_PICKS[@]}"; do
        rm -f "$PLUGIN_APK_DIR/$pname.apk"
    done

    # ═══════════════════════════════════════════════════════════
    #  构建插件（聚合工程：一次 Gradle 调用构建全部选中项）
    # ═══════════════════════════════════════════════════════════
    GRADLE_TASKS=()
    for pname in "${PLUGIN_PICKS[@]}"; do
        echo " - 插件 $pname ($BUILD_TYPE)"
        GRADLE_TASKS+=(":bhbox-plugin-$pname:app:assemble$BUILD_TYPE")
    done

    echo ""
    echo "==> 构建插件..."
    cd "$SCRIPT_DIR"
    ./gradlew "${GRADLE_TASKS[@]}" --no-build-cache
    if [ $? -ne 0 ]; then
        echo "插件构建失败！"
        read -p "按回车键返回菜单..."
        continue
    fi

    # 收集 APK 并重命名（release 和 debug 输出目录不同）
    for pname in "${PLUGIN_PICKS[@]}"; do
        pdir="$SCRIPT_DIR/bhbox-plugin-$pname"
        apk_src=$(find "$pdir/app/build/outputs/apk/$BUILD_TYPE" -maxdepth 1 -name "*.apk" 2>/dev/null | head -1)
        if [ -n "$apk_src" ]; then
            cp -f "$apk_src" "$PLUGIN_APK_DIR/$pname.apk"
            echo "    -> $pname.apk"
        fi
    done

    # ═══════════════════════════════════════════════════════════
    #  构建结果
    # ═══════════════════════════════════════════════════════════
    echo ""
    echo "==> 构建完成："
    for pname in "${PLUGIN_PICKS[@]}"; do
        [ -f "$PLUGIN_APK_DIR/$pname.apk" ] && ls -lh "$PLUGIN_APK_DIR/$pname.apk"
    done

    echo ""
    read -p "按回车键返回菜单..."
done

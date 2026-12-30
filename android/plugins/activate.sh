#!/bin/sh
set -eu
export PATH="/opt/homebrew/bin:/usr/local/bin:$HOME/Library/Android/sdk/platform-tools:$PATH"
echo "请先在剪贴桥 → 设置 → 高级功能 → 插件中启用网络诊断，并保持 USB 连接。"
adb -d shell 'set -e
apk=$(pm path --user 0 com.loez.cliprelay | head -1)
case "$apk" in package:*/base.apk) ;; *) exit 1;; esac
if pidof cliprelay-network >/dev/null; then echo "采集进程已存在，请查看手机状态"; exit 0; fi
export CLASSPATH="${apk#package:}"
nohup setsid app_process /system/bin --nice-name=cliprelay-network com.loez.cliprelay.NetworkProbe </dev/null >/dev/null 2>&1 &
pid=$!
sleep 12
if kill -0 "$pid" 2>/dev/null; then echo "辅助进程已启动，请在手机确认采样次数递增后拔线。"; else echo "未激活。请确认手机正在等待激活，然后重试。"; exit 1; fi'

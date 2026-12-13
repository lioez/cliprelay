import Foundation

public enum USBActivation {
    // Only a single USB transport is accepted. No serial, path or input is interpolated.
    static let launch = """
    set -e
    umask 077
    d=$(mktemp -d /data/local/tmp/cliprelay.XXXXXXXX)
    trap 'rm -f "$d/helper.dex" "$d/state"; rmdir "$d"' EXIT
    cat > "$d/helper.dex"
    chmod 400 "$d/helper.dex"
    CLASSPATH="$d/helper.dex" setsid app_process /system/bin --nice-name=cliprelay-usb com.loez.cliprelay.usb.ClipRelayUsb </dev/null >"$d/state" 2>/dev/null &
    pid=$!
    for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do
      if grep -qx READY "$d/state"; then echo READY; exit 0; fi
      kill -0 "$pid" 2>/dev/null || exit 1
      sleep 0.2
    done
    exit 1
    """

    public static func activate() async -> String {
        let home = FileManager.default.homeDirectoryForCurrentUser.path
        let paths = ["/opt/homebrew/bin/adb", "/usr/local/bin/adb", home + "/Library/Android/sdk/platform-tools/adb"]
        guard let path = paths.first(where: FileManager.default.isExecutableFile(atPath:)) else {
            return "未找到 ADB。请安装 Android SDK Platform-Tools 后重试。"
        }
        guard let url = Bundle.main.url(forResource: "ClipRelayUsb", withExtension: "dex"),
              let dex = try? Data(contentsOf: url), !dex.isEmpty else {
            return "安装包缺少增强组件，请重新安装完整版。"
        }
        let adb = CLIClient(executablePath: path, timeout: 12)
        guard let state = await adb.run(["-d", "get-state"]).data,
              String(decoding: state, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines) == "device" else {
            return "请只连接一台手机，打开 USB 调试并在手机上允许此电脑调试。"
        }
        let result = await adb.run(["-d", "shell", "-T", launch], stdin: dex)
        guard let data = result.data,
              String(decoding: data, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines) == "READY" else {
            return "未能激活。请确认手机显示「等待 Mac 激活」，若已启用则无需重复激活。"
        }
        return "已激活，可拔线。运行状态请看手机通知，重启后需重新激活。"
    }
}

import Cocoa
import FinderSync

@objc(ClipRelayFinderSync)
final class ClipRelayFinderSync: FIFinderSync {
    override init() {
        super.init()
        updateWatchedDirectories()
        let center = NSWorkspace.shared.notificationCenter
        center.addObserver(
            self,
            selector: #selector(volumesChanged(_:)),
            name: NSWorkspace.didMountNotification,
            object: nil
        )
        center.addObserver(
            self,
            selector: #selector(volumesChanged(_:)),
            name: NSWorkspace.didUnmountNotification,
            object: nil
        )
    }

    deinit {
        NSWorkspace.shared.notificationCenter.removeObserver(self)
    }

    @objc private func volumesChanged(_ notification: Notification) {
        updateWatchedDirectories()
    }

    private func updateWatchedDirectories() {
        var urls: Set<URL> = [URL(fileURLWithPath: "/")]
        if let mounted = FileManager.default.mountedVolumeURLs(
            includingResourceValuesForKeys: nil,
            options: [.skipHiddenVolumes]
        ) {
            for volume in mounted {
                urls.insert(volume)
            }
        }
        FIFinderSyncController.default().directoryURLs = urls
    }

    override func menu(for menuKind: FIMenuKind) -> NSMenu? {
        guard menuKind == .contextualMenuForItems else { return nil }
        guard let selected = FIFinderSyncController.default().selectedItemURLs(),
              let first = selected.first else {
            return nil
        }
        var isDir: ObjCBool = false
        if FileManager.default.fileExists(atPath: first.path, isDirectory: &isDir), isDir.boolValue {
            return nil
        }

        let menu = NSMenu(title: "")
        let item = NSMenuItem(
            title: "用剪贴桥发送",
            action: #selector(sendSelectedFile(_:)),
            keyEquivalent: ""
        )
        item.target = self
        if let icon = NSImage(systemSymbolName: "paperplane", accessibilityDescription: "用剪贴桥发送") {
            icon.isTemplate = true
            item.image = icon
        }
        menu.addItem(item)
        return menu
    }

    @objc private func sendSelectedFile(_ sender: Any?) {
        guard let selected = FIFinderSyncController.default().selectedItemURLs(),
              let first = selected.first else {
            return
        }
        var comps = URLComponents()
        comps.scheme = "cliprelay"
        comps.host = "send"
        comps.queryItems = [URLQueryItem(name: "path", value: first.path)]
        guard let actionURL = comps.url else { return }
        NSWorkspace.shared.open(actionURL)
    }
}

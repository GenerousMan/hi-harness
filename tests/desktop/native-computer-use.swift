import Foundation
import CoreGraphics

@main struct NativeComputerUseCheck {
    @MainActor static func main() async throws {
        let endpoint = ComputerUseConnection.endpoint
        for url in ["ws://example.org/v1/sync", "wss://foo:bar@example.org/v1/sync",
                    "ws://127.0.0.1/v1/sync?token=bad", "ws://127.0.0.1/other"] {
            precondition(endpoint(URL(string: url)!, true) == nil)
        }
        let remote = URL(string: "wss://example.org/v1/sync")!
        precondition(endpoint(remote, false) == nil)
        precondition(endpoint(remote, true)?.absoluteString == "wss://example.org/v1/devices/executor")

        let target: [String: Any] = ["appId": "org.example.Card", "windowId": 42]
        for action: [String: Any] in [
            ["type": "click", "x": true, "y": 2],
            ["type": "click", "x": 1, "y": 2, "delivery_mode": "foreground"],
            ["type": "observe", "screenshot_out_file": "/tmp/example"],
            ["type": "key", "key": "q", "modifiers": ["cmd"]],
            ["type": "type", "text": "hello\nworld"]
        ] {
            precondition((try? ComputerUseAction(target.merging(action) { _, value in value })) == nil)
        }
        let hover = ComputerUseCursor.hover(CGPoint(x: -12, y: 8))
        precondition(Set(hover.keys) == ["x", "y", "button"] && hover["button"] as? String == "none")
        func window(_ id: UInt32, _ order: Int) -> ComputerUseWindow {
            ComputerUseWindow([
                "window_id": id, "pid": Int32(12), "is_on_screen": true, "z_index": order, "layer": 0,
                "bounds": ["x": 10.0, "y": 20.0, "width": 500.0, "height": 350.0]
            ], pid: 12)!
        }
        let observed = window(42, 1)
        precondition(observed.isTopWindow(in: [observed]))
        precondition(!observed.isTopWindow(in: [window(57, 2), observed]))
        precondition(!observed.isTopWindow(in: [observed, window(57, 1)]))

        let syncURL = URL(string: CommandLine.arguments[1])!
        let transport = LocalTransport()
        let sync = DesktopSync(session: transport.session)
        var closed = false
        sync.open(id: "scope", url: syncURL, token: "test-token", agentId: "test-agent", cursor: nil, onReady: {
            let channel = ComputerUseConnection(session: transport.session)
            channel.open(syncURL: syncURL, token: "test-token", agentId: "test-agent", paired: false, isCurrent: { true })
            return { channel.close(); closed = true }
        }) { envelope in
            if let event = envelope["event"] as? [String: Any], event["type"] as? String == "done" { sync.close() }
        }
        for _ in 0..<500 {
            if closed { break }
            try await Task.sleep(for: .milliseconds(20))
        }
        precondition(closed, "Expected device channel to close with sync")
        transport.session.invalidateAndCancel()
    }
}

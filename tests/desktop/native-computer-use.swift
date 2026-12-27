import Foundation
import CoreGraphics

@main struct NativeComputerUseCheck {
    @MainActor static func main() async throws {
        let endpoint = ComputerUseConnection.endpoint
        for url in ["http://example.org", "https://foo:bar@example.org",
                    "http://127.0.0.1?token=bad", "http://127.0.0.1/other"] {
            precondition(endpoint(url, true) == nil)
        }
        precondition(endpoint("https://example.org", false) == nil)
        precondition(endpoint("https://example.org", true)?.absoluteString == "wss://example.org/v1/devices/executor")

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

        let transport = LocalTransport()
        let channel = ComputerUseConnection(session: transport.session)
        channel.open(service: CommandLine.arguments[1], token: "test-token", agentId: "test-agent",
                     descriptor: false, isCurrent: { true })
        _ = await Task.detached { readLine() }.value
        channel.close()
        transport.session.invalidateAndCancel()
    }
}

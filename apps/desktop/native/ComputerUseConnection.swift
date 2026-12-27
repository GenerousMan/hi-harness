import Foundation
import SystemConfiguration

/// One device channel per authenticated desktop sync. Never replay input after reconnect.
@MainActor final class ComputerUseConnection {
    private let session: URLSession
    private var socket: URLSessionWebSocketTask?
    private var reader: Task<Void, Never>?
    private var expiry: Task<Void, Never>?
    private var running: (id: String, task: Task<Void, Never>)?
    private var executor: ComputerUseExecutor?

    init(session: URLSession) { self.session = session }

    static var installed: Bool {
        guard let directory = Bundle.main.privateFrameworksURL else { return false }
        return FileManager.default.fileExists(atPath: directory.appendingPathComponent("libcua_driver_sdk.dylib").path)
            && FileManager.default.isExecutableFile(atPath: Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers/cua-driver").path)
    }

    static func endpoint(_ syncURL: URL, paired: Bool) -> URL? {
        guard var url = URLComponents(url: syncURL, resolvingAgainstBaseURL: false),
              let host = url.host, !host.isEmpty, url.path == "/v1/sync",
              url.user == nil, url.password == nil, url.query == nil, url.fragment == nil,
              (url.scheme == "ws" && ["127.0.0.1", "::1", "[::1]"].contains(host)) ||
              (url.scheme == "wss" && paired) else { return nil }
        url.path = "/v1/devices/executor"
        return url.url
    }

    func open(syncURL: URL, token: String, agentId: String, paired: Bool, isCurrent: @escaping () -> Bool) {
        close()
        guard isCurrent(), !token.isEmpty, token.utf16.count <= 8192,
              !agentId.isEmpty, agentId.utf16.count <= 160,
              let url = Self.endpoint(syncURL, paired: paired) else { return }
        let current = session.webSocketTask(with: url)
        current.maximumMessageSize = 16 * 1024
        socket = current
        expiry = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(10)) } catch { return }
            if self?.socket === current { self?.close() }
        }
        current.resume()
        reader = Task { [weak self] in
            defer { if self?.socket === current { self?.close() } }
            do {
                let name = (SCDynamicStoreCopyComputerName(nil, nil) as String? ?? "Mac")
                    .trimmingCharacters(in: .whitespacesAndNewlines)
                let safeName = !name.isEmpty && name.utf16.count <= 128 && name.rangeOfCharacter(from: .controlCharacters) == nil
                try await Self.send(["version": 1, "type": "auth", "token": token, "agentId": agentId,
                                     "adapter": "hi-cua", "platform": "macos", "name": safeName ? name : "Mac"], to: current)
                var ready = false
                while !Task.isCancelled {
                    guard case .string(let text) = try await current.receive(),
                          let frame = try JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any],
                          let version = frame["version"] as? NSNumber, CFGetTypeID(version) != CFBooleanGetTypeID(), version == 1,
                          let self, self.socket === current, isCurrent(), !Task.isCancelled else { return }
                    if !ready {
                        guard frame.count == 2, frame["type"] as? String == "ready" else { return }
                        self.expiry?.cancel()
                        ready = true
                    } else if frame.count == 2, let id = frame["cancel"] as? String {
                        if self.running?.id == id { self.release() }
                    } else {
                        guard frame.count == 3, let id = frame["id"] as? String, UUID(uuidString: id) != nil,
                              let action = frame["action"] as? [String: Any], self.running == nil else { return }
                        self.execute(id, action, socket: current, isCurrent: isCurrent)
                    }
                }
            } catch {
                if !Task.isCancelled { NSLog("Desktop executor channel unavailable") }
            }
        }
    }

    private func execute(_ id: String, _ action: [String: Any], socket: URLSessionWebSocketTask,
                         isCurrent: @escaping () -> Bool) {
        expiry?.cancel()
        expiry = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(90)) } catch { return }
            if self?.socket === socket { self?.release() }
        }
        let task = Task { [weak self] in
            guard let self, self.socket === socket, isCurrent(), !Task.isCancelled else { return }
            let result: [String: Any]
            do {
                if action.count == 1, action["type"] as? String == "release" {
                    self.expiry?.cancel()
                    self.executor?.close()
                    self.executor = nil
                    result = ["ok": true]
                } else {
                    let executor = try self.executor ?? ComputerUseExecutor(restriction: ProcessInfo.processInfo.environment["HH_CUA_APPS"])
                    self.executor = executor
                    result = try await executor.execute(action)
                }
            } catch let error as ComputerUseError {
                result = ["ok": false, "error": error.code]
            } catch {
                result = ["ok": false, "error": "execution_failed"]
            }
            guard self.socket === socket, !Task.isCancelled, isCurrent() else { return }
            self.running = nil
            do {
                try await Self.send(["version": 1, "id": id, "result": result], to: socket)
            } catch {
                if self.socket === socket { self.close() }
            }
        }
        running = (id, task)
    }

    private static func send(_ frame: [String: Any], to socket: URLSessionWebSocketTask) async throws {
        let data = try JSONSerialization.data(withJSONObject: frame, options: .withoutEscapingSlashes)
        try await socket.send(.string(String(decoding: data, as: UTF8.self)))
    }

    private func release() {
        expiry?.cancel()
        expiry = nil
        running?.task.cancel()
        running = nil
        executor?.close()
        executor = nil
    }

    func close() {
        reader?.cancel()
        reader = nil
        socket?.cancel(with: .goingAway, reason: nil)
        socket = nil
        release()
    }
}

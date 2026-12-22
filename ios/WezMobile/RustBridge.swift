import Foundation
import WezMobileCore

enum RustBridge {
    static func coreVersion() -> String {
        guard let raw = wezmobile_ios_version() else {
            return "unknown"
        }
        defer { wezmobile_ios_free_string(raw) }
        return String(cString: raw)
    }
}

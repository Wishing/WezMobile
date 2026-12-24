import Combine
import Foundation

enum AppLanguage: String, CaseIterable, Identifiable {
    case system = "system"
    case english = "en"
    case chineseSimplified = "zh-Hans"

    var id: String { rawValue }

    @MainActor var displayName: String {
        switch self {
        case .system:
            return L10n.tr("settings_language_system")
        case .english:
            return L10n.tr("settings_language_english")
        case .chineseSimplified:
            return L10n.tr("settings_language_simplified_chinese")
        }
    }

    static let userDefaultsKey = "app_language"

    static func load() -> AppLanguage {
        guard let raw = UserDefaults.standard.string(forKey: userDefaultsKey),
              let lang = AppLanguage(rawValue: raw) else {
            return .system
        }
        return lang
    }

    func save() {
        UserDefaults.standard.set(rawValue, forKey: Self.userDefaultsKey)
    }

    var resolvedLocaleCode: String? {
        switch self {
        case .system:
            return nil
        case .english:
            return "en"
        case .chineseSimplified:
            return "zh-Hans"
        }
    }
}

@MainActor
final class LocalizationManager: ObservableObject {
    static let shared = LocalizationManager()

    @Published var language: AppLanguage {
        didSet {
            language.save()
            bundle = Self.resolveBundle(for: language)
        }
    }

    private(set) var bundle: Bundle

    private init() {
        let initial = AppLanguage.load()
        self.language = initial
        self.bundle = Self.resolveBundle(for: initial)
    }

    func string(forKey key: String) -> String {
        bundle.localizedString(forKey: key, value: key, table: nil)
    }

    func string(forKey key: String, _ args: [CVarArg]) -> String {
        let format = string(forKey: key)
        guard !args.isEmpty else { return format }
        return String(format: format, locale: effectiveLocale, arguments: args)
    }

    var effectiveLocale: Locale {
        if let code = language.resolvedLocaleCode {
            return Locale(identifier: code)
        }
        return Locale.autoupdatingCurrent
    }

    private static func resolveBundle(for language: AppLanguage) -> Bundle {
        guard let code = language.resolvedLocaleCode else {
            return .main
        }
        if let path = Bundle.main.path(forResource: code, ofType: "lproj"),
           let localized = Bundle(path: path) {
            return localized
        }
        return .main
    }
}

enum L10n {
    @MainActor
    static func tr(_ key: String, _ args: CVarArg...) -> String {
        LocalizationManager.shared.string(forKey: key, args)
    }

    static func trSync(_ key: String, _ args: CVarArg...) -> String {
        let lang = AppLanguage.load()
        let bundle: Bundle
        let locale: Locale
        if let code = lang.resolvedLocaleCode,
           let path = Bundle.main.path(forResource: code, ofType: "lproj"),
           let localized = Bundle(path: path) {
            bundle = localized
            locale = Locale(identifier: code)
        } else {
            bundle = .main
            locale = Locale.autoupdatingCurrent
        }
        let format = bundle.localizedString(forKey: key, value: key, table: nil)
        guard !args.isEmpty else { return format }
        return String(format: format, locale: locale, arguments: args)
    }
}

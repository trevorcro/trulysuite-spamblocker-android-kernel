// truly_call_directory's iPhone side (2026-12-14, the user asked for
// "native extension versions of Spam Shield"). An iPhone lets no app see a
// call as it comes in, so there is no live screening as on Android: an app
// may only give iOS a list of numbers to block and numbers to label, through
// a Call Directory extension of its own, which iOS runs when asked to reload
// it and keeps the numbers in its own database. So the work is split:
//
//   * Dart (call_directory.dart) works out the numbers, sorts them and
//     writes them as files into the App Group's folder, which the app and
//     its extension share;
//   * the extension (the app's ios/extensions/CallDirectory) reads those
//     files and hands the numbers to iOS;
//   * this plugin is the little in between that needs Apple's API: where
//     the App Group's folder is, "reload the extension now", whether the
//     user has turned the extension on, and its page in Settings.
//
// The App Group's entitlement is the app's (Runner.entitlements) and the
// extension's, never this plugin's. Channel "trulysuite/call_directory":
//   container {group}     -> the App Group folder's path, or nil (no
//                            entitlement: the build was not signed with it)
//   reload {extension}    -> {ok, code}: code is "" when ok, else one of
//                            disabled, notFound, interrupted, outOfOrder,
//                            duplicates, tooMany, busy, incremental, unknown
//   status {extension}    -> "enabled", "disabled" or "unknown"
//   openSettings          -> true when Settings opened (iOS 13.4+)
//   country               -> the phone's region ("CA"), or nil
import CallKit
import Flutter
import Foundation
import UIKit

public class TrulyCallDirectoryPlugin: NSObject, FlutterPlugin {
    public static func register(with registrar: FlutterPluginRegistrar) {
        let channel = FlutterMethodChannel(
            name: "trulysuite/call_directory", binaryMessenger: registrar.messenger())
        registrar.addMethodCallDelegate(TrulyCallDirectoryPlugin(), channel: channel)
    }

    public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
        let args = call.arguments as? [String: Any] ?? [:]
        switch call.method {
        case "container":
            guard let group = args["group"] as? String,
                  let url = FileManager.default.containerURL(
                      forSecurityApplicationGroupIdentifier: group)
            else {
                result(nil)
                return
            }
            result(url.path)
        case "reload":
            guard let id = args["extension"] as? String else {
                result(["ok": false, "code": "notFound"])
                return
            }
            CXCallDirectoryManager.sharedInstance.reloadExtension(withIdentifier: id) { error in
                let code = error.map { TrulyCallDirectoryPlugin.code($0) } ?? ""
                DispatchQueue.main.async {
                    result(["ok": error == nil, "code": code])
                }
            }
        case "status":
            guard let id = args["extension"] as? String else {
                result("unknown")
                return
            }
            CXCallDirectoryManager.sharedInstance.getEnabledStatusForExtension(
                withIdentifier: id
            ) { status, _ in
                let word: String
                switch status {
                case .enabled: word = "enabled"
                case .disabled: word = "disabled"
                default: word = "unknown"
                }
                DispatchQueue.main.async { result(word) }
            }
        case "openSettings":
            CXCallDirectoryManager.sharedInstance.openSettings { error in
                DispatchQueue.main.async { result(error == nil) }
            }
        case "country":
            result(Locale.current.region?.identifier)
        default:
            result(FlutterMethodNotImplemented)
        }
    }

    /// A reload's error as one word, which Dart says in plain words.
    private static func code(_ error: Error) -> String {
        guard let e = error as? CXErrorCodeCallDirectoryManagerError else {
            return "unknown"
        }
        switch e.code {
        case .extensionDisabled: return "disabled"
        case .noExtensionFound: return "notFound"
        case .loadingInterrupted: return "interrupted"
        case .entriesOutOfOrder: return "outOfOrder"
        case .duplicateEntries: return "duplicates"
        case .maximumEntriesExceeded: return "tooMany"
        case .currentlyLoading: return "busy"
        case .unexpectedIncrementalRemoval: return "incremental"
        default: return "unknown"
        }
    }
}

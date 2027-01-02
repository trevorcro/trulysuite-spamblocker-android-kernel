import Flutter
import UIKit
import UserNotifications

/// Reminders on the iPhone (2026-12-28): the part of TrulyRemindersPlugin.kt
/// that rings them. `reminders` {items: [{key, at, title, body, action}]}
/// replaces the set of reminder notifications, each shown by iOS at its time
/// with the app closed. They have no Done or Snooze button yet, so
/// `reminderEvents` is always empty.
public class TrulyRemindersPlugin: NSObject, FlutterPlugin {
  /// Ours among the app's notifications.
  private static let prefix = "truly.reminder."

  public static func register(with registrar: FlutterPluginRegistrar) {
    let channel = FlutterMethodChannel(
      name: "trustedmutuals/reminders", binaryMessenger: registrar.messenger())
    registrar.addMethodCallDelegate(TrulyRemindersPlugin(), channel: channel)
  }

  public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    switch call.method {
    case "reminders":
      let arguments = call.arguments as? [String: Any]
      let items = arguments?["items"] as? [[String: Any]] ?? []
      Self.replace(items) { DispatchQueue.main.async { result(nil) } }
    case "reminderEvents":
      result([[String: Any]]())
    default:
      result(FlutterMethodNotImplemented)
    }
  }

  private static func replace(_ items: [[String: Any]], done: @escaping () -> Void) {
    let center = UNUserNotificationCenter.current()
    center.getPendingNotificationRequests { pending in
      center.removePendingNotificationRequests(
        withIdentifiers: pending.map(\.identifier).filter { $0.hasPrefix(prefix) })
      let ahead = items.filter { time($0).timeIntervalSinceNow > 1 }
      if ahead.isEmpty {
        done()
        return
      }
      // iOS asks the person the first time only.
      center.requestAuthorization(options: [.alert, .sound]) { allowed, _ in
        if allowed {
          for item in ahead { add(item, to: center) }
        }
        done()
      }
    }
  }

  private static func time(_ item: [String: Any]) -> Date {
    let at = (item["at"] as? NSNumber)?.doubleValue ?? 0
    return Date(timeIntervalSince1970: at / 1000)
  }

  private static func add(_ item: [String: Any], to center: UNUserNotificationCenter) {
    guard let key = item["key"] as? String else { return }
    let content = UNMutableNotificationContent()
    content.title = item["title"] as? String ?? ""
    content.body = item["body"] as? String ?? ""
    content.sound = .default
    let parts = Calendar.current.dateComponents(
      [.year, .month, .day, .hour, .minute, .second], from: time(item))
    center.add(
      UNNotificationRequest(
        identifier: prefix + key, content: content,
        trigger: UNCalendarNotificationTrigger(dateMatching: parts, repeats: false)))
  }
}

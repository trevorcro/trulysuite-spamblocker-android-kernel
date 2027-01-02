// A web sign-in on the iPhone (2026-12-23, first for Mail's Sign in with
// Google): the page in ASWebAuthenticationSession, iOS's own sign-in sheet,
// which hands back the address the page sends to the app's scheme.
//
// Channel `trulysuite/web_auth`, method `authenticate` {url, callbackScheme,
// ephemeral}: the address it ended on, nil when the person closed the sheet,
// or an error ("busy" while one is showing, "failed").
import AuthenticationServices
import Flutter
import UIKit

public class TrulyWebAuthPlugin: NSObject, FlutterPlugin,
  ASWebAuthenticationPresentationContextProviding
{
  private var session: ASWebAuthenticationSession?

  public static func register(with registrar: FlutterPluginRegistrar) {
    let channel = FlutterMethodChannel(name: "trulysuite/web_auth",
                                       binaryMessenger: registrar.messenger())
    registrar.addMethodCallDelegate(TrulyWebAuthPlugin(), channel: channel)
  }

  public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    guard call.method == "authenticate" else {
      result(FlutterMethodNotImplemented)
      return
    }
    guard let args = call.arguments as? [String: Any],
          let text = args["url"] as? String, let url = URL(string: text),
          let scheme = args["callbackScheme"] as? String, !scheme.isEmpty
    else {
      result(FlutterError(code: "failed", message: "no address or scheme", details: nil))
      return
    }
    if session != nil {
      result(FlutterError(code: "busy", message: "a sign-in is already showing", details: nil))
      return
    }
    let started = ASWebAuthenticationSession(url: url, callbackURLScheme: scheme) {
      [weak self] back, error in
      DispatchQueue.main.async {
        self?.session = nil
        if let back = back {
          result(back.absoluteString)
        } else if let e = error as? ASWebAuthenticationSessionError,
                  e.code == .canceledLogin {
          result(nil)
        } else {
          result(FlutterError(code: "failed",
                              message: error?.localizedDescription ?? "no answer",
                              details: nil))
        }
      }
    }
    started.presentationContextProvider = self
    started.prefersEphemeralWebBrowserSession = (args["ephemeral"] as? Bool) ?? false
    session = started
    if !started.start() {
      session = nil
      result(FlutterError(code: "failed", message: "the sign-in sheet did not open", details: nil))
    }
  }

  public func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
    let windows = UIApplication.shared.connectedScenes
      .compactMap { $0 as? UIWindowScene }
      .flatMap { $0.windows }
    return windows.first { $0.isKeyWindow } ?? windows.first ?? ASPresentationAnchor()
  }
}

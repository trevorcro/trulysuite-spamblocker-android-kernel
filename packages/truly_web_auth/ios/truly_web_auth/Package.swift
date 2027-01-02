// swift-tools-version: 5.9
// truly_web_auth on the iPhone (2026-12-23): a web sign-in in
// ASWebAuthenticationSession (TrulyWebAuthPlugin).
import PackageDescription

let package = Package(
    name: "truly_web_auth",
    platforms: [
        .iOS("15.0"),
    ],
    products: [
        .library(name: "truly-web-auth", targets: ["truly_web_auth"])
    ],
    dependencies: [],
    targets: [
        .target(
            name: "truly_web_auth",
            dependencies: [],
            resources: [
                .process("PrivacyInfo.xcprivacy")
            ]
        )
    ]
)

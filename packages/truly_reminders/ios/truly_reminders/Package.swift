// swift-tools-version: 5.9
// truly_reminders on the iPhone (2026-12-28): reminders as notifications
// (TrulyRemindersPlugin).
import PackageDescription

let package = Package(
    name: "truly_reminders",
    platforms: [
        .iOS("15.0"),
    ],
    products: [
        .library(name: "truly-reminders", targets: ["truly_reminders"])
    ],
    dependencies: [],
    targets: [
        .target(
            name: "truly_reminders",
            dependencies: [],
            resources: [
                .process("PrivacyInfo.xcprivacy")
            ]
        )
    ]
)

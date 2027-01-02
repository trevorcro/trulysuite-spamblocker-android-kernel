// swift-tools-version: 5.9
// truly_call_directory on the iPhone (2026-12-14): the app's Call Directory
// extension reloaded, its state asked, its Settings page opened
// (TrulyCallDirectoryPlugin). The same code as ../truly_call_directory.podspec.
import PackageDescription

let package = Package(
    name: "truly_call_directory",
    platforms: [
        .iOS("16.0")
    ],
    products: [
        .library(name: "truly-call-directory", targets: ["truly_call_directory"])
    ],
    dependencies: [],
    targets: [
        .target(
            name: "truly_call_directory",
            dependencies: [],
            linkerSettings: [
                .linkedFramework("CallKit")
            ]
        )
    ]
)

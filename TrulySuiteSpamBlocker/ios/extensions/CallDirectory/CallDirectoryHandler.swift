// Truly Suite Spam Shield's Call Directory extension (2026-12-14, the user
// asked for "native extension versions of Spam Shield"). An iPhone lets no
// app screen a call as it rings, so this is the iPhone's Spam Shield: iOS
// runs it when the app asks (or when the user turns it on in Settings >
// Apps > Phone > Call Blocking & Identification), it hands iOS the numbers
// to block and the numbers to label, and iOS keeps them and acts on every
// call itself, the app closed or not.
//
// The app (lib/services/spam_filter.dart through packages/
// truly_call_directory) works the numbers out and writes them into the App
// Group folder they share, CallDirectory/:
//   blocked.i64   the numbers to block (the user's block list, and the
//                 spam list too when they chose Block for it)
//   labelled.i64  the numbers to label (the spam list)
//   label.txt     the label ("Spam")
// each .i64 a run of little-endian int64 E.164 numbers (14035551234),
// sorted and without repeats, as iOS insists. The files are mapped, not
// read in: an extension gets a few MB of memory and a country's spam list
// can be hundreds of thousands of numbers.
//
// Every request is a full load: on an incremental one everything iOS has is
// removed first, so a number taken off a list is never left behind.
import CallKit
import Foundation

final class CallDirectoryHandler: CXCallDirectoryProvider {
    static let appGroup = "group.com.trulysuite.spamblocker"
    static let folder = "CallDirectory"

    enum Failure: Error {
        case noAppGroup
    }

    override func beginRequest(with context: CXCallDirectoryExtensionContext) {
        context.delegate = self
        guard let base = FileManager.default.containerURL(
            forSecurityApplicationGroupIdentifier: Self.appGroup)
        else {
            context.cancelRequest(withError: Failure.noAppGroup)
            return
        }
        let dir = base.appendingPathComponent(Self.folder, isDirectory: true)

        if context.isIncremental {
            context.removeAllBlockingEntries()
            context.removeAllIdentificationEntries()
        }

        each(in: dir.appendingPathComponent("blocked.i64")) { number in
            context.addBlockingEntry(withNextSequentialPhoneNumber: number)
        }

        let label = Self.label(at: dir.appendingPathComponent("label.txt"))
        each(in: dir.appendingPathComponent("labelled.i64")) { number in
            context.addIdentificationEntry(
                withNextSequentialPhoneNumber: number, label: label)
        }

        context.completeRequest()
    }

    /// The label the app chose, "Spam" when there is none.
    private static func label(at url: URL) -> String {
        guard let data = try? Data(contentsOf: url),
              let text = String(data: data, encoding: .utf8)?
                .trimmingCharacters(in: .whitespacesAndNewlines),
              !text.isEmpty
        else {
            return "Spam"
        }
        return text
    }

    /// Each number in [url], in order, skipping any that is not above the
    /// one before it (iOS fails the whole load on one out of order or
    /// repeated). A missing file is no numbers.
    private func each(in url: URL, _ add: (CXCallDirectoryPhoneNumber) -> Void) {
        guard let data = try? Data(contentsOf: url, options: .alwaysMapped) else {
            return
        }
        let count = data.count / 8
        var last: Int64 = 0
        data.withUnsafeBytes { (raw: UnsafeRawBufferPointer) in
            var i = 0
            while i < count {
                // Released every few thousand: a label's string is bridged
                // for each entry.
                autoreleasepool {
                    let end = min(i + 5000, count)
                    while i < end {
                        let number = Int64(littleEndian: raw.loadUnaligned(
                            fromByteOffset: i * 8, as: Int64.self))
                        i += 1
                        if number > last {
                            add(number)
                            last = number
                        }
                    }
                }
            }
        }
    }
}

extension CallDirectoryHandler: CXCallDirectoryExtensionContextDelegate {
    func requestFailed(
        for extensionContext: CXCallDirectoryExtensionContext, withError error: Error
    ) {
        // The app sees the failure as its reload's error, and says it.
        NSLog("Spam Shield call directory: \(error.localizedDescription)")
    }
}

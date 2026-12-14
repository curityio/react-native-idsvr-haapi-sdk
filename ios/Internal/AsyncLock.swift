//
// Copyright (C) 2026 Curity AB. All rights reserved.
//
// The contents of this file are the property of Curity AB.
// You may not copy or use this file, in either source code
// or executable form, except in compliance with terms
// set by Curity AB.
//
// For further information, please contact Curity AB.
//
import Foundation

/// A lock for `async` code: ``withLock(_:)`` runs one body at a time, and a
/// caller that finds the lock held suspends — it never blocks a thread — until
/// every caller that came before it has finished, in arrival order.
///
/// The lock is released on every exit from the body, a thrown error included.
/// A waiting caller is not cancellable: it keeps its place and runs its body
/// when its turn comes.
final class AsyncLock: @unchecked Sendable {
    /// Guards ``isHeld`` and ``waiters``; never held across an `await`.
    private let stateLock = NSLock()
    private var isHeld = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func withLock<T>(_ body: () async throws -> T) async rethrows -> T {
        await acquire()
        defer { release() }
        return try await body()
    }

    private func acquire() async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let acquired = stateLock.withLock { () -> Bool in
                if isHeld {
                    waiters.append(continuation)
                    return false
                }
                isHeld = true
                return true
            }
            if acquired { continuation.resume() }
        }
    }

    /// Hands the lock straight to the longest waiter, or frees it when none waits.
    private func release() {
        let next = stateLock.withLock { () -> CheckedContinuation<Void, Never>? in
            if waiters.isEmpty {
                isHeld = false
                return nil
            }
            return waiters.removeFirst()
        }
        next?.resume()
    }
}

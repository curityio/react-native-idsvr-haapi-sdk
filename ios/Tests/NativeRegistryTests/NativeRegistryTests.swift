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
import XCTest
@testable import RNIdsvrHaapiSdk

// MARK: - Mock Resolvers

/// A resolver that always returns a fixed URLSession for a specific key.
private struct StubURLSessionResolver: Resolver {
    typealias Item = URLSession
    let matchingKey: String
    let session: URLSession

    func resolve(for key: String) -> URLSession? {
        key == matchingKey ? session : nil
    }
}

/// A resolver that returns a fixed Bundle for a specific key.
private struct StubBundleResolver: Resolver {
    typealias Item = Bundle
    let matchingKey: String
    let bundle: Bundle

    func resolve(for key: String) -> Bundle? {
        key == matchingKey ? bundle : nil
    }
}

/// Answers fixed sessions for some keys and counts how often it is asked, whatever the key.
private final class CountingSessionResolver: Resolver, @unchecked Sendable {
    typealias Item = URLSession
    private let lock = NSLock()
    private let sessions: [String: URLSession]
    private var count = 0

    init(_ sessions: [String: URLSession]) {
        self.sessions = sessions
    }

    var asked: Int {
        lock.lock()
        defer { lock.unlock() }
        return count
    }

    func resolve(for key: String) -> URLSession? {
        lock.lock()
        defer { lock.unlock() }
        count += 1
        return sessions[key]
    }
}

/// Answers a fixed bundle for one key and counts how often it is asked, whatever the key.
private final class CountingBundleResolver: Resolver, @unchecked Sendable {
    typealias Item = Bundle
    private let lock = NSLock()
    private let key: String
    private let bundle: Bundle
    private var count = 0

    init(key: String, bundle: Bundle) {
        self.key = key
        self.bundle = bundle
    }

    var asked: Int {
        lock.lock()
        defer { lock.unlock() }
        return count
    }

    func resolve(for key: String) -> Bundle? {
        lock.lock()
        defer { lock.unlock() }
        count += 1
        return key == self.key ? bundle : nil
    }
}

/// How often a resolver is asked.
private final class AskCount: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0

    var value: Int {
        lock.lock()
        defer { lock.unlock() }
        return count
    }

    func record() {
        lock.lock()
        defer { lock.unlock() }
        count += 1
    }
}

// Resolvers that answer nothing and count how often they are asked; each one's kind is the type it returns.
// One class per kind rather than one generic class: the SDK's `Resolver` shares its name with an App Intents
// protocol, so Xcode records compile-time metadata for every type conforming to it, and Xcode 27.2's App
// Intents step can't read that record for a generic class ("invalid String value generic class").

private final class NothingSessionSubclassResolver: Resolver, @unchecked Sendable {
    private let count = AskCount()
    var asked: Int { count.value }
    func resolve(for key: String) -> AppURLSession? { count.record(); return nil }
}

private final class NothingStringResolver: Resolver, @unchecked Sendable {
    private let count = AskCount()
    var asked: Int { count.value }
    func resolve(for key: String) -> String? { count.record(); return nil }
}

private final class NothingAnyResolver: Resolver, @unchecked Sendable {
    private let count = AskCount()
    var asked: Int { count.value }
    func resolve(for key: String) -> (any Sendable)? { count.record(); return nil }
}

private final class NothingBaseKindResolver: Resolver, @unchecked Sendable {
    private let count = AskCount()
    var asked: Int { count.value }
    func resolve(for key: String) -> BaseKind? { count.record(); return nil }
}

private final class NothingBundleResolver: Resolver, @unchecked Sendable {
    private let count = AskCount()
    var asked: Int { count.value }
    func resolve(for key: String) -> Bundle? { count.record(); return nil }
}

/// An app's own `URLSession` subclass, never instantiated: only its type is the resolver's kind.
private final class AppURLSession: URLSession, @unchecked Sendable {}

/// A class hierarchy of the test's own: `URLSession`'s and `Bundle`'s only superclass, `NSObject`, isn't
/// `Sendable`, so no resolver's kind can be it.
private class BaseKind: @unchecked Sendable {}
private final class DerivedKind: BaseKind, @unchecked Sendable {}

/// Answers `"custom"` with the SDK's own default session, looked up on `registry` while it is being asked.
private struct WrappingSessionResolver: Resolver {
    typealias Item = URLSession
    let registry: NativeRegistry

    func resolve(for key: String) -> URLSession? {
        key == "custom" ? registry.urlSession(for: "default") : nil
    }
}

/// Carries a lookup's result out of the queue it ran on.
private final class SessionBox: @unchecked Sendable {
    var session: URLSession?
}

/// A resolver whose Item type is not URLSession.
private struct StringResolver: Resolver {
    typealias Item = String

    func resolve(for key: String) -> String? {
        "value-for-\(key)"
    }
}

// MARK: - Tests

final class NativeRegistryTests: XCTestCase {

    func testEmptyRegistryReturnsNil() {
        let registry = NativeRegistry()
        XCTAssertNil(registry.urlSession(for: "anything"))
    }

    func testInitWithResolvers() {
        let session = URLSession(configuration: .ephemeral)
        let resolver = StubURLSessionResolver(matchingKey: "ephemeral", session: session)
        let registry = NativeRegistry([resolver])

        let result = registry.urlSession(for: "ephemeral")
        XCTAssertTrue(result === session)
    }

    func testAddResolver() {
        let registry = NativeRegistry()
        XCTAssertNil(registry.urlSession(for: "added"))

        let session = URLSession(configuration: .ephemeral)
        registry.addResolver(StubURLSessionResolver(matchingKey: "added", session: session))

        let result = registry.urlSession(for: "added")
        XCTAssertTrue(result === session)
    }

    func testNonURLSessionResolverIgnored() {
        let registry = NativeRegistry([StringResolver()])
        XCTAssertNil(registry.urlSession(for: "any-key"))
    }

    func testFirstMatchWins() {
        let first = URLSession(configuration: .ephemeral)
        let second = URLSession(configuration: .default)
        let registry = NativeRegistry([
            StubURLSessionResolver(matchingKey: "key", session: first),
            StubURLSessionResolver(matchingKey: "key", session: second),
        ])

        let result = registry.urlSession(for: "key")
        XCTAssertTrue(result === first)
    }

    func testAddedResolverTakesPriority() {
        let defaultSession = URLSession(configuration: .default)
        let customSession = URLSession(configuration: .ephemeral)
        let registry = NativeRegistry([
            StubURLSessionResolver(matchingKey: "key", session: defaultSession),
        ])

        registry.addResolver(StubURLSessionResolver(matchingKey: "key", session: customSession))

        let result = registry.urlSession(for: "key")
        XCTAssertTrue(result === customSession)
    }

    func testUnrecognizedKeyReturnsNil() {
        let session = URLSession(configuration: .ephemeral)
        let registry = NativeRegistry([
            StubURLSessionResolver(matchingKey: "known", session: session),
        ])

        XCTAssertNil(registry.urlSession(for: "unknown"))
    }

    // MARK: Custom values resolve as they always have

    func testTheMostRecentlyAddedSessionResolverForACustomValueWins() {
        let older = URLSession(configuration: .ephemeral)
        let newer = URLSession(configuration: .ephemeral)
        let registry = NativeRegistry()
        registry.addResolver(StubURLSessionResolver(matchingKey: "custom", session: older))
        registry.addResolver(StubURLSessionResolver(matchingKey: "custom", session: newer))

        XCTAssertTrue(registry.urlSession(for: "custom") === newer)
    }

    func testTheMostRecentlyAddedBundleResolverForACustomValueWins() {
        let older = Bundle.main
        let newer = Bundle(for: NativeRegistryTests.self)
        let registry = NativeRegistry()
        registry.addResolver(StubBundleResolver(matchingKey: "custom", bundle: older))
        registry.addResolver(StubBundleResolver(matchingKey: "custom", bundle: newer))

        XCTAssertTrue(registry.bundle(for: "custom") === newer)
    }

    // MARK: The SDK's own values on the registry the SDK reads

    func testAnAppResolverForTheDefaultAndEphemeralSessionsIsNeverAskedAndTheSdkSessionsAreUsed() {
        let registry = NativeRegistry.withSdkDefaults()
        let appSession = URLSession(configuration: .ephemeral)
        let app = CountingSessionResolver(["default": appSession, "ephemeral": appSession])
        registry.addResolver(app)

        let defaultSession = registry.urlSession(for: "default")
        let ephemeralSession = registry.urlSession(for: "ephemeral")

        XCTAssertNotNil(defaultSession)
        XCTAssertNotNil(ephemeralSession)
        XCTAssertFalse(defaultSession === appSession)
        XCTAssertFalse(ephemeralSession === appSession)
        XCTAssertEqual(app.asked, 0)
    }

    func testAnAppResolverForTheMainBundleIsNeverAskedAndTheMainBundleIsUsed() {
        let registry = NativeRegistry.withSdkDefaults()
        let app = CountingBundleResolver(key: "main", bundle: Bundle(for: NativeRegistryTests.self))
        registry.addResolver(app)

        XCTAssertTrue(registry.bundle(for: "main") === Bundle.main)
        XCTAssertEqual(app.asked, 0)
    }

    // Providing the SDK's own resolver again replaces the earlier one, which is never asked again.
    func testTheLatestSdkResolverForAKindReplacesTheEarlierOne() {
        let registry = NativeRegistry.withSdkDefaults()
        let first = CountingSessionResolver(["default": URLSession(configuration: .ephemeral)])
        let second = CountingSessionResolver(["default": URLSession(configuration: .ephemeral)])
        registry.provideSdkResolver(first)
        registry.provideSdkResolver(second)

        _ = registry.urlSession(for: "default")

        XCTAssertEqual(first.asked, 0)
        XCTAssertEqual(second.asked, 1)
    }

    func testValuesTheSdkDoesNotOwnStillComeFromAppResolvers() {
        let registry = NativeRegistry.withSdkDefaults()
        let custom = URLSession(configuration: .ephemeral)
        registry.addResolver(StubURLSessionResolver(matchingKey: "custom", session: custom))

        XCTAssertTrue(registry.urlSession(for: "custom") === custom)
    }

    // Custom is how an app uses its own session. Its resolver also answering the default value changes
    // nothing and isn't reported: the configuration doesn't use the default.
    func testACustomSessionIsTheAppsOwnEvenWhenItsResolverAlsoAnswersTheDefault() {
        let registry = NativeRegistry.withSdkDefaults()
        let appSession = URLSession(configuration: .ephemeral)
        registry.addResolver(CountingSessionResolver(["custom": appSession, "default": appSession]))
        var config = RNHaapiConfigurationRecord()
        config.iosConfig.urlSessionOption = .custom

        XCTAssertTrue(registry.urlSession(for: config.iosConfig.urlSessionOption.rawValue) === appSession)
        XCTAssertEqual(ignoredResolverWarnings(config: config, registry: registry), [])
    }

    // A resolver for a value the SDK doesn't own may look up the SDK's own value of its kind while it is being
    // asked; the lookup gets the SDK's session, never an app resolver's. Off the test's thread with a timeout,
    // so a registry that can't be re-entered fails the test instead of hanging it.
    func testANestedDefaultSessionLookupGetsTheSdkSessionNeverTheApps() {
        let registry = NativeRegistry.withSdkDefaults()
        let appSession = URLSession(configuration: .ephemeral)
        registry.addResolver(StubURLSessionResolver(matchingKey: "default", session: appSession))
        registry.addResolver(WrappingSessionResolver(registry: registry))
        let result = SessionBox()
        let looked = expectation(description: "the custom lookup returns")

        DispatchQueue.global().async {
            result.session = registry.urlSession(for: "custom")
            looked.fulfill()
        }

        wait(for: [looked], timeout: 5)
        XCTAssertNotNil(result.session)
        XCTAssertFalse(result.session === appSession)
    }

    // MARK: A resolver is asked only about the kind it serves

    func testASessionLookupNeverAsksABundleResolver() {
        let registry = NativeRegistry()
        let appSession = URLSession(configuration: .ephemeral)
        let sessions = CountingSessionResolver(["custom": appSession])
        let bundles = CountingBundleResolver(key: "custom", bundle: Bundle(for: NativeRegistryTests.self))
        registry.addResolver(sessions)
        registry.addResolver(bundles)

        XCTAssertTrue(registry.urlSession(for: "custom") === appSession)
        XCTAssertEqual(sessions.asked, 1)
        XCTAssertEqual(bundles.asked, 0)
    }

    func testAResolverOfASessionSubclassIsAskedAboutSessions() {
        let registry = NativeRegistry()
        let subclass = NothingSessionSubclassResolver()
        registry.addResolver(subclass)

        XCTAssertNil(registry.urlSession(for: "custom"))
        XCTAssertEqual(subclass.asked, 1)
    }

    // A kind that isn't a class can't be ruled out, so its resolvers are asked; their answers are discarded.
    func testResolversOfKindsThatAreNotClassesAreAsked() {
        let registry = NativeRegistry()
        let strings = NothingStringResolver()
        let anything = NothingAnyResolver()
        registry.addResolver(strings)
        registry.addResolver(anything)

        XCTAssertNil(registry.urlSession(for: "custom"))
        XCTAssertEqual(strings.asked, 1)
        XCTAssertEqual(anything.asked, 1)
    }

    func testTheProbeAsksResolversOfASuperclassAndSkipsUnrelatedClasses() {
        let registry = NativeRegistry()
        let base = NothingBaseKindResolver()
        let bundles = NothingBundleResolver()
        registry.addResolver(base)
        registry.addResolver(bundles)

        XCTAssertEqual(registry.appResolversAnswering("custom", as: DerivedKind.self), [])
        XCTAssertEqual(base.asked, 1)
        XCTAssertEqual(bundles.asked, 0)
    }

    func testConcurrentAccess() {
        let registry = NativeRegistry()
        let iterations = 1000

        DispatchQueue.concurrentPerform(iterations: iterations) { i in
            if i.isMultiple(of: 2) {
                let session = URLSession(configuration: .ephemeral)
                registry.addResolver(
                    StubURLSessionResolver(matchingKey: "key-\(i)", session: session)
                )
            } else {
                _ = registry.urlSession(for: "key-\(i)")
            }
        }

        // If we reach here without crashing, concurrent access is safe.
    }
}

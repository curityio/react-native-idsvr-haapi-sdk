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
import IdsvrHaapiSdk
import XCTest
@testable import RNIdsvrHaapiSdk

/// An app resolver on the shared registry answering the URL-session keys the SDK owns. The shared registry
/// can't remove a resolver, so `deactivate()` switches it off once a test is done.
private final class AppSDKOwnedSessionResolver: Resolver, @unchecked Sendable {
    typealias Item = URLSession
    private let lock = NSLock()
    private var active = true
    private var count = 0
    private let session = URLSession(configuration: .ephemeral)

    var asked: Int {
        lock.lock()
        defer { lock.unlock() }
        return count
    }

    func deactivate() {
        lock.lock()
        defer { lock.unlock() }
        active = false
    }

    func resolve(for key: String) -> URLSession? {
        lock.lock()
        defer { lock.unlock() }
        guard active else { return nil }
        count += 1
        return key == "default" || key == "ephemeral" ? session : nil
    }
}

/// An app resolver on the shared registry answering the main-bundle key the SDK owns; see above for `deactivate()`.
private final class AppMainBundleResolver: Resolver, @unchecked Sendable {
    typealias Item = Bundle
    private let lock = NSLock()
    private var active = true
    private var count = 0

    var asked: Int {
        lock.lock()
        defer { lock.unlock() }
        return count
    }

    func deactivate() {
        lock.lock()
        defer { lock.unlock() }
        active = false
    }

    func resolve(for key: String) -> Bundle? {
        lock.lock()
        defer { lock.unlock() }
        guard active else { return nil }
        count += 1
        return key == "main" ? Bundle(for: AppMainBundleResolver.self) : nil
    }
}

/// The values the SDK owns — the default and ephemeral URL sessions and the main bundle — come from the SDK
/// while the configuration is converted, even when an app resolver on the shared registry answers their key.
/// The conversions themselves may fail afterwards on these minimal records; what matters is that the app
/// resolver is never asked.
final class SdkOwnedValueResolutionTests: XCTestCase {
    private var appSessions: AppSDKOwnedSessionResolver!
    private var appBundles: AppMainBundleResolver!

    override func setUp() {
        super.setUp()
        appSessions = AppSDKOwnedSessionResolver()
        appBundles = AppMainBundleResolver()
        NativeRegistry.shared.addResolver(appSessions)
        NativeRegistry.shared.addResolver(appBundles)
    }

    override func tearDown() {
        appSessions.deactivate()
        appBundles.deactivate()
        super.tearDown()
    }

    func testTheDefaultAndEphemeralSessionsNeverAskAnAppResolver() {
        for option in [URLSessionOption.default, .ephemeral] {
            var record = RNHaapiConfigurationRecord()
            record.iosConfig.urlSessionOption = option
            _ = try? HaapiConfiguration(record: record)
        }

        XCTAssertEqual(appSessions.asked, 0)
    }

    func testTheMainBundleNeverAsksAnAppResolverForAnyClientAuthenticationThatLoadsFiles() {
        var mtls = ClientAuthenticationMethodConfigurationRecord()
        mtls.kind = .mtls
        mtls.pkcs12Filename = "client"
        mtls.pkcs12Passphrase = "passphrase"
        mtls.serverPEMFilename = "server"
        mtls.bundleOption = .main

        var keyPinning = ClientAuthenticationMethodConfigurationRecord()
        keyPinning.kind = .mtlsKeyPinning
        keyPinning.pkcs12Filename = "client"
        keyPinning.pkcs12Passphrase = "passphrase"
        keyPinning.serverKeyPinnings = []
        keyPinning.bundleOption = .main

        var jwt = ClientAuthenticationMethodConfigurationRecord()
        jwt.kind = .jwtAsymmetric
        jwt.pemFilename = "client"
        jwt.asymmetricAlgorithm = .es256
        jwt.bundleOption = .main

        for record in [mtls, keyPinning, jwt] {
            _ = try? record.toAuthMethod(NativeRegistry.shared)
        }

        XCTAssertEqual(appBundles.asked, 0)
    }
}

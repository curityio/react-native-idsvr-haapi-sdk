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

/// An app resolver answering the URL-session keys the SDK owns.
private struct OwnedKeySessionResolver: Resolver {
    typealias Item = URLSession
    let session: URLSession

    func resolve(for key: String) -> URLSession? {
        key == "default" || key == "ephemeral" ? session : nil
    }
}

/// A second app resolver type, so two conflicting resolvers can be told apart by type.
private struct AnotherOwnedKeySessionResolver: Resolver {
    typealias Item = URLSession
    let session: URLSession

    func resolve(for key: String) -> URLSession? {
        key == "default" ? session : nil
    }
}

/// An app resolver answering the main-bundle key the SDK owns.
private struct MainBundleResolver: Resolver {
    typealias Item = Bundle

    func resolve(for key: String) -> Bundle? {
        key == "main" ? Bundle(for: IgnoredResolverAuditTests.self) : nil
    }
}

private let sessionField = "iosConfig.urlSessionOption"
private let bundleField = "iosConfig.clientAuthenticationMethodConfiguration.bundleOption"

private func answered(_ resolver: Any.Type, key: String, field: String) -> String {
    "NativeRegistry: \(String(reflecting: resolver)) answers '\(key)' for \(field), a value the SDK always supplies "
        + "itself; the SDK uses its own. To use your resolver, have it answer 'custom' and select Custom for \(field)."
}

final class IgnoredResolverAuditTests: XCTestCase {
    private var registry: NativeRegistry!
    private let appSession = URLSession(configuration: .ephemeral)

    override func setUp() {
        super.setUp()
        registry = NativeRegistry.withSdkDefaults()
    }

    private func config(
        session: URLSessionOption = .custom,
        clientAuthentication kind: ClientAuthenticationKind = .none,
        bundle: BundleOption? = nil
    ) -> RNHaapiConfigurationRecord {
        var record = RNHaapiConfigurationRecord()
        record.iosConfig.urlSessionOption = session
        record.iosConfig.clientAuthenticationMethodConfiguration.kind = kind
        record.iosConfig.clientAuthenticationMethodConfiguration.bundleOption = bundle
        return record
    }

    private func warnings(_ config: RNHaapiConfigurationRecord) -> [String] {
        ignoredResolverWarnings(config: config, registry: registry)
    }

    func testAnAppResolverAnsweringTheDefaultSessionIsReported() {
        registry.addResolver(OwnedKeySessionResolver(session: appSession))
        let resolver = String(reflecting: OwnedKeySessionResolver.self)

        XCTAssertEqual(warnings(config(session: .default)), [
            "NativeRegistry: \(resolver) answers 'default' for iosConfig.urlSessionOption, a value the SDK always "
                + "supplies itself; the SDK uses its own. To use your resolver, have it answer 'custom' and select "
                + "Custom for iosConfig.urlSessionOption."
        ])
    }

    func testAnAppResolverAnsweringTheEphemeralSessionIsReported() {
        registry.addResolver(OwnedKeySessionResolver(session: appSession))

        XCTAssertEqual(
            warnings(config(session: .ephemeral)),
            [answered(OwnedKeySessionResolver.self, key: "ephemeral", field: sessionField)]
        )
    }

    func testNothingIsReportedForACustomSession() {
        registry.addResolver(OwnedKeySessionResolver(session: appSession))

        XCTAssertEqual(warnings(config(session: .custom)), [])
    }

    func testAnAppResolverAnsweringTheMainBundleIsReportedForEachClientAuthenticationThatLoadsFiles() {
        registry.addResolver(MainBundleResolver())

        for kind in [ClientAuthenticationKind.mtls, .mtlsKeyPinning, .jwtAsymmetric] {
            XCTAssertEqual(
                warnings(config(clientAuthentication: kind, bundle: .main)),
                [answered(MainBundleResolver.self, key: "main", field: bundleField)],
                "\(kind)"
            )
        }
    }

    func testTheMainBundleIsNotUsedByClientAuthenticationThatLoadsNoFiles() {
        registry.addResolver(MainBundleResolver())

        for kind in [ClientAuthenticationKind.none, .secret, .jwtSymmetric] {
            XCTAssertEqual(warnings(config(clientAuthentication: kind, bundle: .main)), [], "\(kind)")
        }
    }

    func testNothingIsReportedForACustomBundle() {
        registry.addResolver(MainBundleResolver())

        XCTAssertEqual(warnings(config(clientAuthentication: .mtls, bundle: .custom)), [])
    }

    func testNothingIsReportedWithoutAConflictingResolver() {
        XCTAssertEqual(warnings(config(session: .default, clientAuthentication: .mtls, bundle: .main)), [])
    }

    func testEachConflictingResolverIsReportedMostRecentFirst() {
        registry.addResolver(OwnedKeySessionResolver(session: appSession))
        registry.addResolver(AnotherOwnedKeySessionResolver(session: appSession))

        XCTAssertEqual(warnings(config(session: .default)), [
            answered(AnotherOwnedKeySessionResolver.self, key: "default", field: sessionField),
            answered(OwnedKeySessionResolver.self, key: "default", field: sessionField)
        ])
    }

    func testAResolvedValueNeverReachesAWarning() {
        registry.addResolver(OwnedKeySessionResolver(session: appSession))
        registry.addResolver(MainBundleResolver())

        let warnings = warnings(config(session: .default, clientAuthentication: .mtls, bundle: .main))

        XCTAssertEqual(warnings.count, 2)
        let resolvedValues = [String(describing: appSession), String(describing: Bundle(for: Self.self))]
        XCTAssertFalse(warnings.contains { warning in resolvedValues.contains { warning.contains($0) } })
    }
}

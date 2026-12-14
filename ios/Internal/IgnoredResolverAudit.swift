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

/// Returns one warning for each app resolver on `registry` that answers an SDK-owned value `config` uses. The
/// SDK uses its own implementation for those values whatever the app resolvers answer; the warnings make the
/// ignored resolvers visible. They name the configuration field, the key and the resolver's type, never a
/// resolved value.
func ignoredResolverWarnings(config: RNHaapiConfigurationRecord, registry: NativeRegistry) -> [String] {
    var warnings = [String]()
    let sessionOption = config.iosConfig.urlSessionOption
    if sessionOption == .default || sessionOption == .ephemeral {
        let field = "iosConfig.urlSessionOption"
        warnings += registry.appResolversAnswering(sessionOption.rawValue, as: URLSession.self).map {
            answeredMessage(resolver: $0, key: sessionOption.rawValue, field: field)
        }
    }
    let clientAuthentication = config.iosConfig.clientAuthenticationMethodConfiguration
    let loadsFiles = [ClientAuthenticationKind.mtls, .mtlsKeyPinning, .jwtAsymmetric]
        .contains(clientAuthentication.kind)
    if loadsFiles, clientAuthentication.bundleOption == .main {
        let field = "iosConfig.clientAuthenticationMethodConfiguration.bundleOption"
        warnings += registry.appResolversAnswering(BundleOption.main.rawValue, as: Bundle.self).map {
            answeredMessage(resolver: $0, key: BundleOption.main.rawValue, field: field)
        }
    }
    return warnings
}

private func answeredMessage(resolver: String, key: String, field: String) -> String {
    "NativeRegistry: \(resolver) answers '\(key)' for \(field), a value the SDK always supplies itself; "
        + "the SDK uses its own. To use your resolver, have it answer 'custom' and select Custom for \(field)."
}

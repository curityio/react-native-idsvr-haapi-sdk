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

/// Extends ``NativeRegistry`` with the default ``shared`` singleton, which holds the SDK's own
/// resolvers. The registry class itself is in `NativeRegistry.swift`; every build of the module
/// compiles both files together, so `shared` is always available.
extension NativeRegistry {
    /// The registry the SDK reads at initialization. The SDK supplies its own `default` and `ephemeral` URL
    /// sessions and `main` bundle; the app's resolvers serve the `custom` values.
    public static let shared = withSdkDefaults()

    /// Creates a registry the way ``shared`` is created: the SDK owns the `default` and `ephemeral` URL
    /// sessions and the `main` bundle, and provides its own resolvers for them.
    static func withSdkDefaults() -> NativeRegistry {
        let registry = NativeRegistry(sdkOwnedKeys: [
            ObjectIdentifier(URLSession.self): [URLSessionOption.default.rawValue, URLSessionOption.ephemeral.rawValue],
            ObjectIdentifier(Bundle.self): [BundleOption.main.rawValue]
        ])
        registry.provideSdkResolver(URLSessionResolver())
        registry.provideSdkResolver(DefaultBundleResolver())
        return registry
    }
}

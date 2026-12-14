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

/// A thread-safe service locator through which host apps supply platform-specific dependencies — a
/// `URLSession`, a `Bundle` — as ``Resolver`` instances.
///
/// Host apps call ``addResolver(_:)`` once, at bootstrap and before the first initialization, to supply their
/// own implementation for an option's `custom` value (e.g., a custom `URLSession` backed by a pinned TLS
/// configuration).
///
/// A lookup asks only the resolvers whose ``Resolver/Item`` can be the type looked up, most recently added
/// first: when `Item` is a class, the same class, a subclass or a superclass; when it isn't a class, always.
/// A `Bundle` resolver, for example, is never asked for a URL session.
///
/// On ``shared``, every other option value — the `default` and `ephemeral` URL sessions and the `main`
/// bundle — is the SDK's own: a resolver the app registers for it is never used, and an initialization whose
/// configuration uses that value logs a warning naming the resolver. A registry created with ``init(_:)``
/// owns no values; the SDK reads only ``shared``.
///
/// All access is guarded by an `NSRecursiveLock`, making the registry safe to read and
/// mutate from any thread or Swift concurrency context. A resolver may look up another value, such as the SDK's
/// own `default` session, while it is being asked.
public final class NativeRegistry: @unchecked Sendable {
    private let lock = NSRecursiveLock()
    private var resolvers = [any Resolver]()
    private var sdkResolvers = [ObjectIdentifier: any Resolver]()
    private var sdkOwnedKeys = [ObjectIdentifier: Set<String>]()
    private var tokenEndpointListener: OAuthTokenManager.TokenEndpointResponseListener?

    /// Creates a new registry, optionally pre-populated with resolvers.
    /// - Parameter resolvers: An array of resolvers available at construction time.
    public init(_ resolvers: [any Resolver] = []) {
        self.resolvers = resolvers
    }

    /// Creates a registry in which the SDK owns `sdkOwnedKeys`: per item type, the keys only the SDK's own
    /// resolver answers.
    init(sdkOwnedKeys: [ObjectIdentifier: Set<String>]) {
        self.sdkOwnedKeys = sdkOwnedKeys
    }

    /// Provides the SDK's own resolver for its item type, replacing the one held for that type, and returns
    /// the replaced one.
    @discardableResult
    func provideSdkResolver(_ resolver: any Resolver) -> (any Resolver)? {
        lock.lock()
        defer { lock.unlock() }
        let kind = ObjectIdentifier(itemType(of: resolver))
        let previous = sdkResolvers[kind]
        sdkResolvers[kind] = resolver
        return previous
    }

    private func itemType<R: Resolver>(of _: R) -> Any.Type {
        R.Item.self
    }

    /// Whether `resolver` can serve a lookup of `type`: a resolver whose `Item` is a class is asked only about
    /// that class, its subclasses and its superclasses; one whose `Item` isn't a class can't be ruled out.
    private func canServe<R: Resolver, Value>(_ resolver: R, _ type: Value.Type) -> Bool {
        guard (R.Item.self as Any.Type) is AnyClass else { return true }
        return R.Item.self is Value.Type || Value.self is R.Item.Type
    }

    /// Inserts a resolver in front of the resolvers added before it, so it takes priority over them during
    /// lookups of a type its ``Resolver/Item`` can be. It never takes priority over a value the SDK owns on
    /// ``shared``.
    /// - Parameter resolver: The resolver to register.
    public func addResolver(_ resolver: any Resolver) {
        lock.lock()
        defer { lock.unlock() }
        resolvers.insert(resolver, at: 0)
    }

    /// Returns the first `URLSession` resolved for the given key, or `nil`
    /// if no registered resolver can provide one.
    ///
    /// On ``shared``, the `default` and `ephemeral` sessions come from the SDK's own resolver, never an app's.
    /// - Parameter key: A key passed to each resolver (e.g., a ``URLSessionOption`` raw value).
    public func urlSession(for key: String) -> URLSession? {
        resolve(key, as: URLSession.self)
    }

    /// Returns the first `Bundle` resolved for the given key, or `nil`
    /// if no registered resolver can provide one.
    ///
    /// On ``shared``, the `main` bundle comes from the SDK's own resolver, never an app's.
    /// - Parameter key: A key passed to each resolver (e.g., a ``BundleOption`` raw value).
    public func bundle(for key: String) -> Bundle? {
        resolve(key, as: Bundle.self)
    }

    /// Asks each app resolver that can serve `type` for `key`, most recently added first, and returns the type
    /// names of those that answer a value of `type`. The SDK's own resolvers are never asked.
    func appResolversAnswering<Value>(_ key: String, as type: Value.Type) -> [String] {
        lock.lock()
        defer { lock.unlock() }
        return resolvers.compactMap { resolver in
            guard canServe(resolver, type) else { return nil }
            return resolver.resolve(for: key) is Value ? String(reflecting: Swift.type(of: resolver)) : nil
        }
    }

    /// On ``shared``, a key the SDK owns for `type` is answered only by the SDK's own resolver, and app
    /// resolvers aren't asked; any other key goes to the app resolvers that can serve `type`, most recently
    /// added first.
    private func resolve<Value>(_ key: String, as type: Value.Type) -> Value? {
        lock.lock()
        defer { lock.unlock() }
        let kind = ObjectIdentifier(type)
        if sdkOwnedKeys[kind]?.contains(key) == true {
            return sdkResolvers[kind]?.resolve(for: key) as? Value
        }
        for resolver in resolvers where canServe(resolver, type) {
            if let value = resolver.resolve(for: key) as? Value {
                return value
            }
        }
        return nil
    }

    /// Stores a token endpoint response listener that will be invoked whenever
    /// the SDK receives a token response from the Curity Identity Server.
    /// - Parameter listener: The listener to register.
    public func setTokenEndpointResponseListener(_ listener: OAuthTokenManager.TokenEndpointResponseListener) {
        lock.lock()
        defer { lock.unlock() }
        tokenEndpointListener = listener
    }

    /// Returns the currently registered token endpoint response listener, or `nil`
    /// if none has been set.
    public func getTokenEndpointResponseListener() -> OAuthTokenManager.TokenEndpointResponseListener? {
        lock.lock()
        defer { lock.unlock() }
        return tokenEndpointListener
    }
}

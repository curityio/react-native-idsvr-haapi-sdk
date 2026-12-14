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
/// A type that can resolve a dependency for a given string key.
///
/// Conforming types declare the concrete ``Item`` they provide and return `nil` for any key they don't serve:
/// the registry asks a resolver about the keys looked up for a type its ``Item`` can be, including keys meant
/// for other resolvers. Each initialization also asks it about the values the SDK always supplies itself, only
/// to warn when it answers one, so `resolve(for:)` should be quick and free of side effects.
///
/// Declare a resolver as a struct or a non-generic class: in an Xcode 27.2 build, the App Intents metadata
/// step stops the app's build on a generic class that conforms to `Resolver`, a name it shares with an App
/// Intents protocol ("Cannot initialize Kind from invalid String value generic class").
///
/// Register a resolver with ``NativeRegistry/addResolver(_:)``.
public protocol Resolver: Sendable {
    /// The concrete type this resolver provides.
    associatedtype Item: Sendable

    /// Returns the resolved item for `key`, or `nil` if this resolver
    /// cannot handle the given key.
    /// - Parameter key: A string identifier (typically an enum raw value such as ``URLSessionOption``).
    func resolve(for key: String) -> Item?
}

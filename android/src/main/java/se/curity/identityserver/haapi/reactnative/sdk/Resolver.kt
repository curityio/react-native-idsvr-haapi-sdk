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
package se.curity.identityserver.haapi.reactnative.sdk

/**
 * A type that can resolve a dependency for a given string key.
 *
 * Implementations declare the concrete [T] they provide and return `null` for any key they don't serve: the
 * registry asks a resolver about the keys looked up for its kind, including keys meant for other resolvers.
 * A resolver that throws instead fails the lookup that asked it. Each initialization also asks it about the
 * values the SDK always supplies itself, only to warn when it answers one, so `resolve` should be quick and
 * free of side effects.
 *
 * Register a resolver with the kind it serves, e.g. `NativeRegistry.shared.addResolver(RNStorage::class.java,
 * resolver)`.
 */
interface Resolver<T> {
    /**
     * Returns the resolved item for [key], or `null` if this resolver
     * cannot handle the given key.
     */
    fun resolve(key: String): T?
}

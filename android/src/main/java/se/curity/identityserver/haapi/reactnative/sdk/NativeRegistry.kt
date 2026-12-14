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

import android.content.Context
import se.curity.identityserver.haapi.reactnative.sdk.configurations.ApplicationContextOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.CurrentTimeMillisProviderOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.HttpUrlConnectionProviderOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.StorageOption
import se.curity.identityserver.haapi.reactnative.sdk.internal.CurrentTimeMillisResolver
import se.curity.identityserver.haapi.reactnative.sdk.internal.HttpURLConnectionResolver
import se.curity.identityserver.haapi.reactnative.sdk.internal.RNHttpURLConnectionProvider

/**
 * A thread-safe service locator through which host apps supply platform-specific dependencies — storage, key
 * stores, an HTTP connection provider, a clock — as [Resolver] instances.
 *
 * Host apps register their resolvers once, at bootstrap and before the first initialization, to supply their
 * own implementation for an option's `Custom` value (e.g., a custom `HttpURLConnection` provider backed by a
 * pinned TLS configuration). Each resolver is registered with the kind it serves:
 *
 * ```kotlin
 * NativeRegistry.shared.addResolver(RNHttpURLConnectionProvider::class.java, PinnedConnectionResolver())
 * ```
 *
 * A lookup asks only the resolvers registered for a kind related to the one looked up — the same type, a
 * subtype, or a supertype such as `Any` — most recently added first. A resolver registered without a kind,
 * through the constructor or the deprecated single-argument calls, is asked about every kind.
 *
 * On [shared], every option value other than `Custom` — the `Default` storage, application context, HTTP
 * connection provider and clock — is the SDK's own: looked up by its kind, as the SDK does (e.g.
 * `storage("default")`), it comes from the SDK's resolver, never an app's, and an initialization whose
 * configuration uses that value logs a warning naming the resolver. A registry created with the constructor
 * owns no values; the SDK reads only [shared].
 *
 * All access is guarded by a lock, making the registry safe to read and
 * mutate from any thread or coroutine context.
 */
class NativeRegistry(
    resolvers: List<Resolver<*>> = emptyList(),
) {
    private val resolvers = resolvers.map { AppResolver(null, it) }.toMutableList()
    private val sdkResolvers = HashMap<Class<*>, Resolver<*>>()
    private var sdkOwnedKeys: Map<Class<*>, Set<String>> = emptyMap()

    /**
     * Provides the SDK's own resolver for [type], replacing the one held for that kind, and returns the
     * replaced one.
     */
    @Synchronized
    internal fun <T : Any> provideSdkResolver(
        type: Class<T>,
        resolver: Resolver<out T>,
    ): Resolver<*>? = sdkResolvers.put(type, resolver)

    /**
     * Registers [resolver] as serving [type], in front of the resolvers added before it, so it takes priority
     * over them. It is asked only during lookups of a kind related to [type], and never takes priority over a
     * value the SDK owns on [shared].
     */
    @Synchronized
    fun <T : Any> addResolver(
        type: Class<T>,
        resolver: Resolver<out T>,
    ) {
        resolvers.add(0, AppResolver(type, resolver))
    }

    /**
     * Registers [resolver] as serving [type], as [addResolver] does, after removing any previously added
     * resolver of the same concrete class. Resolvers of other classes are untouched.
     *
     * A release build optimized with R8 can merge classes, so resolvers of different classes in your source
     * can share one class at run time and this call can remove another of your resolvers. In such a build,
     * register each resolver once with [addResolver] instead.
     */
    @Synchronized
    fun <T : Any> replaceResolver(
        type: Class<T>,
        resolver: Resolver<out T>,
    ) {
        insertReplacingSameClass(AppResolver(type, resolver))
    }

    /**
     * Registers [resolver] without a kind, in front of the resolvers added before it: it is asked about every
     * kind looked up. It never takes priority over a value the SDK owns on [shared].
     */
    @Deprecated("Register the resolver with the kind it serves, e.g. addResolver(RNStorage::class.java, resolver).")
    @Synchronized
    fun addResolver(resolver: Resolver<*>) {
        resolvers.add(0, AppResolver(null, resolver))
    }

    /**
     * Registers [resolver] without a kind, as the single-argument [addResolver] does, after removing any
     * previously added resolver of the same concrete class. Resolvers of other classes are untouched.
     *
     * A release build optimized with R8 can merge classes, so resolvers of different classes in your source
     * can share one class at run time and this call can remove another of your resolvers. In such a build,
     * register each resolver once with [addResolver] instead.
     */
    @Deprecated(
        "Replace the resolver with the kind it serves, e.g. replaceResolver(RNStorage::class.java, resolver).",
    )
    @Synchronized
    fun replaceResolver(resolver: Resolver<*>) {
        insertReplacingSameClass(AppResolver(null, resolver))
    }

    private fun insertReplacingSameClass(entry: AppResolver) {
        resolvers.removeAll { it.resolver::class == entry.resolver::class }
        resolvers.add(0, entry)
    }

    /**
     * Returns the first resolved value of type [type] for the given [key], or `null`
     * if no registered resolver can provide one.
     *
     * On [shared], a [key] the SDK owns for [type] is answered only by the SDK's own resolver — or `null`
     * while the SDK hasn't provided it yet — and app resolvers aren't asked. Ownership is per exact kind: a
     * lookup by a related kind, such as `Any`, goes to the app resolvers.
     */
    @Synchronized
    fun <T : Any> resolve(
        key: String,
        type: Class<T>,
    ): T? {
        if (key in sdkOwnedKeys[type].orEmpty()) {
            return sdkResolvers[type]?.resolve(key)?.takeIf { type.isInstance(it) }?.let { type.cast(it) }
        }
        for (entry in resolvers) {
            if (!entry.canServe(type)) continue
            val result = entry.resolver.resolve(key)
            if (result != null && type.isInstance(result)) {
                return type.cast(result)
            }
        }
        return null
    }

    /**
     * Asks each app resolver that can serve [type] for [key], most recently added first, and reports those that
     * answer a value of [type] or throw. A throwing resolver is reported and the next one is asked; the SDK's
     * own resolvers are never asked.
     */
    @Synchronized
    internal fun appResolversAnswering(
        type: Class<*>,
        key: String,
    ): List<ResolverProbe> =
        resolvers.filter { it.canServe(type) }.mapNotNull { entry ->
            val resolver = entry.resolver
            try {
                resolver
                    .resolve(key)
                    ?.takeIf { type.isInstance(it) }
                    ?.let { ResolverProbe.Answered(resolver.javaClass.name) }
            } catch (e: Exception) {
                ResolverProbe.Threw(resolver.javaClass.name, e.javaClass.name)
            }
        }

    /** An app resolver and the kind it was registered for; one registered without a kind serves every kind. */
    private class AppResolver(
        private val kind: Class<*>?,
        val resolver: Resolver<*>,
    ) {
        fun canServe(type: Class<*>): Boolean =
            kind == null || type.isAssignableFrom(kind) || kind.isAssignableFrom(type)
    }

    // region Convenience look-ups

    /** Returns the first [Context] resolved for the given [key], or `null`. */
    fun applicationContext(key: String): Context? = resolve(key, Context::class.java)

    /** Returns the first [RNStorage] resolved for the given [key], or `null`. */
    fun storage(key: String): RNStorage? = resolve(key, RNStorage::class.java)

    /** Returns the first [RNHttpURLConnectionProvider] resolved for the given [key], or `null`. */
    fun httpURLConnectionProvider(key: String): RNHttpURLConnectionProvider? =
        resolve(key, RNHttpURLConnectionProvider::class.java)

    /** Returns the first [CurrentTimeMillisProvider] resolved for the given [key], or `null`. */
    fun currentTimeMillisProvider(key: String): CurrentTimeMillisProvider? =
        resolve(key, CurrentTimeMillisProvider::class.java)

    /** Returns the first [KeyStore][java.security.KeyStore] resolved for the given [key], or `null`. */
    fun keyStore(key: String): java.security.KeyStore? = resolve(key, java.security.KeyStore::class.java)

    // endregion

    companion object {
        /** The option values whose implementation the SDK always supplies itself, per kind. */
        private val SDK_OWNED_KEYS: Map<Class<*>, Set<String>> =
            mapOf(
                Context::class.java to setOf(ApplicationContextOption.DEFAULT.value),
                RNStorage::class.java to setOf(StorageOption.DEFAULT.value),
                RNHttpURLConnectionProvider::class.java to setOf(HttpUrlConnectionProviderOption.DEFAULT.value),
                CurrentTimeMillisProvider::class.java to setOf(CurrentTimeMillisProviderOption.DEFAULT.value),
            )

        /**
         * Creates a registry the way [shared] is created: the SDK owns its default values, and its own clock
         * and HTTP resolvers are provided. The context and storage resolvers are provided at initialization.
         */
        internal fun withSdkDefaults(): NativeRegistry =
            NativeRegistry().apply {
                sdkOwnedKeys = SDK_OWNED_KEYS
                provideSdkResolver(RNHttpURLConnectionProvider::class.java, HttpURLConnectionResolver())
                provideSdkResolver(CurrentTimeMillisProvider::class.java, CurrentTimeMillisResolver())
            }

        /**
         * The registry the SDK reads at initialization. The SDK supplies its own `Default` storage, application
         * context, HTTP connection provider and clock; the app's resolvers serve the `Custom` values.
         */
        val shared = withSdkDefaults()
    }
}

/** What an app resolver did when the SDK asked it for a value the SDK owns; type names only, never values. */
internal sealed interface ResolverProbe {
    /** The resolver answered with a value of the kind looked up. */
    data class Answered(
        val resolverType: String,
    ) : ResolverProbe

    /** The resolver threw instead of answering. */
    data class Threw(
        val resolverType: String,
        val failureType: String,
    ) : ResolverProbe
}

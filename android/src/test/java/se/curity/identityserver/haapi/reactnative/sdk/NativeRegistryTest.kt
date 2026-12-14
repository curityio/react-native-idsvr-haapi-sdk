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
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import se.curity.identityserver.haapi.reactnative.sdk.configurations.StorageOption
import se.curity.identityserver.haapi.reactnative.sdk.internal.ApplicationContextResolver
import se.curity.identityserver.haapi.reactnative.sdk.internal.RNHttpURLConnectionProvider
import se.curity.identityserver.haapi.reactnative.sdk.internal.StorageResolver
import java.net.HttpURLConnection
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

// region Mock Resolvers

/** A resolver that always returns a fixed value for a specific key. */
private class StubStringResolver(
    private val matchingKey: String,
    private val value: String,
) : Resolver<String> {
    override fun resolve(key: String): String? = if (key == matchingKey) value else null
}

/** A resolver whose Item type is Int (different from String). */
private class IntResolver : Resolver<Int> {
    override fun resolve(key: String): Int? = key.toIntOrNull()
}

/** An in-memory [RNStorage], so a registry test never opens a real store. */
private class InMemoryStorage : RNStorage {
    private val values = mutableMapOf<String, String>()

    override fun delete(key: String) {
        values.remove(key)
    }

    override fun get(key: String): String? = values[key]

    override fun getAll(): Map<String, String> = values.toMap()

    override fun set(
        value: String,
        key: String,
    ) {
        values[key] = value
    }
}

/** Serves [storage] for [StorageOption.CUSTOM], the way a host app's resolver does; `null` serves nothing. */
private class CustomStorageResolver(
    private val storage: RNStorage?,
) : Resolver<RNStorage> {
    override fun resolve(key: String): RNStorage? = storage.takeIf { key == StorageOption.CUSTOM.value }
}

/** A resolver that breaks the contract: it throws for every key instead of returning `null`. */
private class ThrowingResolver : Resolver<Any> {
    override fun resolve(key: String): Any? = throw IllegalStateException("resolver failure")
}

/**
 * Serves a custom storage that, when resolved, also looks up the default storage through [registry] — what a
 * host app's resolver that moves values into the default storage does.
 */
private class NestedDefaultLookupResolver(
    private val registry: NativeRegistry,
) : Resolver<RNStorage> {
    var nestedDefault: RNStorage? = null

    override fun resolve(key: String): RNStorage? {
        if (key != StorageOption.CUSTOM.value) return null
        nestedDefault = registry.storage(StorageOption.DEFAULT.value)
        return InMemoryStorage()
    }
}

/**
 * Asserts that [resolved] is backed by [expected]. The SDK's default storage is handed out wrapped, so the
 * encrypted store can replace its fallback in place for every accessor; a write shows where it lands.
 */
private fun assertWritesTo(
    expected: RNStorage,
    resolved: RNStorage?,
) {
    assertNotNull(resolved)
    resolved!!.set("written", "probe")
    assertEquals("written", expected.get("probe"))
}

/** Answers [value] for [answeredKey] and counts how often it is asked, whatever the key. */
private class CountingResolver(
    private val answeredKey: String,
    private val value: Any,
) : Resolver<Any> {
    var asked = 0

    override fun resolve(key: String): Any? {
        asked++
        return value.takeIf { key == answeredKey }
    }
}

/** Serves a storage for [StorageOption.DEFAULT] and counts how often it is asked. */
private class CountingStorageResolver : Resolver<RNStorage> {
    var asked = 0

    override fun resolve(key: String): RNStorage? {
        asked++
        return InMemoryStorage().takeIf { key == StorageOption.DEFAULT.value }
    }
}

/**
 * A key-store resolver that breaks the contract the way some do: it throws for every key it doesn't know, and
 * counts how often it is asked.
 */
private class ThrowingKeyStoreResolver : Resolver<KeyStore> {
    var asked = 0

    override fun resolve(key: String): KeyStore? {
        asked++
        throw IllegalStateException("unknown key store '$key'")
    }
}

/** Serves an [InMemoryStorage] — a concrete [RNStorage] implementation — for [StorageOption.CUSTOM]. */
private class ConcreteStorageResolver(
    private val storage: InMemoryStorage,
) : Resolver<InMemoryStorage> {
    override fun resolve(key: String): InMemoryStorage? = storage.takeIf { key == StorageOption.CUSTOM.value }
}

/** Serves [value] for [StorageOption.CUSTOM]: one resolver class, whatever kind it is registered for. */
private class CustomValueResolver<T : Any>(
    private val value: T,
) : Resolver<T> {
    override fun resolve(key: String): T? = value.takeIf { key == StorageOption.CUSTOM.value }
}

// endregion

class NativeRegistryTest {
    @Test
    fun emptyRegistryReturnsNull() {
        val registry = NativeRegistry()
        assertNull(registry.resolve("anything", String::class.java))
    }

    @Test
    fun initWithResolvers() {
        val resolver = StubStringResolver("greeting", "hello")
        val registry = NativeRegistry(listOf(resolver))

        assertEquals("hello", registry.resolve("greeting", String::class.java))
    }

    @Test
    fun addResolver() {
        val registry = NativeRegistry()
        assertNull(registry.resolve("added", String::class.java))

        registry.addResolver(String::class.java, StubStringResolver("added", "value"))

        assertEquals("value", registry.resolve("added", String::class.java))
    }

    @Test
    fun nonMatchingTypeIsIgnored() {
        val registry = NativeRegistry(listOf(IntResolver()))
        assertNull(registry.resolve("42", String::class.java))
    }

    @Test
    fun firstMatchWins() {
        val first = "first"
        val second = "second"
        val registry =
            NativeRegistry(
                listOf(
                    StubStringResolver("key", first),
                    StubStringResolver("key", second),
                ),
            )

        assertSame(first, registry.resolve("key", String::class.java))
    }

    @Test
    fun addedResolverTakesPriority() {
        val registry =
            NativeRegistry(
                listOf(
                    StubStringResolver("key", "default"),
                ),
            )

        registry.addResolver(String::class.java, StubStringResolver("key", "custom"))

        assertEquals("custom", registry.resolve("key", String::class.java))
    }

    @Test
    fun unrecognizedKeyReturnsNull() {
        val registry =
            NativeRegistry(
                listOf(
                    StubStringResolver("known", "value"),
                ),
            )

        assertNull(registry.resolve("unknown", String::class.java))
    }

    // region Custom values resolve as they always have

    @Test
    fun theMostRecentlyAddedResolverForACustomValueWins() {
        val older = InMemoryStorage()
        val newer = InMemoryStorage()
        val registry = NativeRegistry()
        registry.addResolver(RNStorage::class.java, CustomStorageResolver(older))
        registry.addResolver(RNStorage::class.java, CustomStorageResolver(newer))

        assertSame(newer, registry.storage(StorageOption.CUSTOM.value))
    }

    // Every resolver asked during a Custom lookup belongs to the app, so a failure there is the app's to fix:
    // it is never skipped in favour of an older resolver of the same kind.
    @Test
    fun aResolverAddedAfterTheAnsweringOneThatThrowsFailsTheCustomLookup() {
        val registry = NativeRegistry()
        registry.addResolver(RNStorage::class.java, CustomStorageResolver(InMemoryStorage()))
        registry.addResolver(Any::class.java, ThrowingResolver())

        val error = assertThrows(IllegalStateException::class.java) { registry.storage(StorageOption.CUSTOM.value) }
        assertEquals("resolver failure", error.message)
    }

    @Test
    fun aCustomValueNoResolverAnswersIsNull() {
        val registry = NativeRegistry()
        registry.addResolver(String::class.java, StubStringResolver("other", "value"))

        assertNull(registry.storage(StorageOption.CUSTOM.value))
    }

    // A resolver serving a custom storage may look up the default storage while it is being resolved; the
    // registry's lock lets that nested lookup through.
    @Test
    fun aCustomResolverCanLookUpTheDefaultStorageWhileBeingResolved() {
        val defaultStorage = InMemoryStorage()
        val registry = NativeRegistry()
        val nested = NestedDefaultLookupResolver(registry)
        registry.addResolver(RNStorage::class.java, StorageResolver(warn = {}) { defaultStorage })
        registry.addResolver(RNStorage::class.java, nested)

        assertNotNull(registry.storage(StorageOption.CUSTOM.value))
        assertWritesTo(defaultStorage, nested.nestedDefault)
    }

    // endregion

    // region The SDK's own values on the registry the SDK reads

    private val defaultKey = StorageOption.DEFAULT.value

    @Test
    fun anAppResolverForTheDefaultClockIsNeverAskedAndTheSdkClockIsUsed() {
        val registry = NativeRegistry.withSdkDefaults()
        val appClock = CurrentTimeMillisProvider { 42L }
        val app = CountingResolver(defaultKey, appClock)
        registry.addResolver(Any::class.java, app)

        val clock = registry.currentTimeMillisProvider(defaultKey)

        assertNotNull(clock)
        assertNotSame(appClock, clock)
        assertEquals(0, app.asked)
    }

    // The deprecated registration, which apps written before the typed one use, gets the same rule.
    @Suppress("DEPRECATION")
    @Test
    fun aKindLessResolverForTheDefaultClockIsNeverAskedAndTheSdkClockIsUsed() {
        val registry = NativeRegistry.withSdkDefaults()
        val appClock = CurrentTimeMillisProvider { 42L }
        val app = CountingResolver(defaultKey, appClock)
        registry.addResolver(app)

        val clock = registry.currentTimeMillisProvider(defaultKey)

        assertNotNull(clock)
        assertNotSame(appClock, clock)
        assertEquals(0, app.asked)
    }

    @Test
    fun anAppResolverForTheDefaultStorageIsNeverAskedAndTheSdkStorageIsUsed() {
        val registry = NativeRegistry.withSdkDefaults()
        val sdkStorage = InMemoryStorage()
        registry.provideSdkResolver(RNStorage::class.java, StorageResolver(warn = {}) { sdkStorage })
        val app = CountingResolver(defaultKey, InMemoryStorage())
        registry.addResolver(Any::class.java, app)

        assertWritesTo(sdkStorage, registry.storage(defaultKey))
        assertEquals(0, app.asked)
    }

    @Test
    fun anAppResolverForTheDefaultContextIsNeverAskedAndTheSdkContextIsUsed() {
        val registry = NativeRegistry.withSdkDefaults()
        val sdkContext = mockk<Context>()
        registry.provideSdkResolver(Context::class.java, ApplicationContextResolver(sdkContext))
        val app = CountingResolver(defaultKey, mockk<Context>())
        registry.addResolver(Any::class.java, app)

        assertSame(sdkContext, registry.applicationContext(defaultKey))
        assertEquals(0, app.asked)
    }

    // The SDK supplies its default HTTP connection provider outside the registry, so the registry has
    // nothing for it — and never the app's.
    @Test
    fun anAppResolverForTheDefaultHttpProviderIsNeverAsked() {
        val registry = NativeRegistry.withSdkDefaults()
        val app = CountingResolver(defaultKey, RNHttpURLConnectionProvider { it.openConnection() as HttpURLConnection })
        registry.addResolver(Any::class.java, app)

        assertNull(registry.httpURLConnectionProvider(defaultKey))
        assertEquals(0, app.asked)
    }

    @Test
    fun theDefaultStorageIsNoneUntilTheSdkProvidesItNeverTheApps() {
        val registry = NativeRegistry.withSdkDefaults()
        registry.addResolver(Any::class.java, CountingResolver(defaultKey, InMemoryStorage()))

        assertNull(registry.storage(defaultKey))
    }

    // An initialization with no accessor open provides a fresh default storage; the registry keeps only the
    // latest, so earlier ones are never asked again.
    @Test
    fun theLatestSdkResolverForAKindReplacesTheEarlierOnes() {
        val registry = NativeRegistry.withSdkDefaults()
        val provided =
            (1..10).map { CountingStorageResolver() }
        provided.forEach { registry.provideSdkResolver(RNStorage::class.java, it) }

        registry.storage(defaultKey)

        assertEquals(1, provided.last().asked)
        assertEquals(List(9) { 0 }, provided.dropLast(1).map { it.asked })
    }

    @Test
    fun providingAnSdkResolverReturnsTheOneItReplaces() {
        val registry = NativeRegistry.withSdkDefaults()
        val first = StorageResolver(warn = {}) { InMemoryStorage() }
        val second = StorageResolver(warn = {}) { InMemoryStorage() }

        assertNull(registry.provideSdkResolver(RNStorage::class.java, first))
        assertSame(first, registry.provideSdkResolver(RNStorage::class.java, second))
    }

    // R8 can merge classes in a release build, so an app resolver can end up with the same runtime class as one
    // of the SDK's own. The SDK provides its resolvers again at every initialization, and that must never
    // remove an app resolver, whatever its class.
    @Test
    fun providingTheSdkResolversNeverRemovesAnAppResolverOfTheSameClass() {
        val registry = NativeRegistry()
        val appContext = mockk<Context>()
        registry.addResolver(Context::class.java, ApplicationContextResolver(appContext))

        repeat(2) { registry.provideSdkResolver(Context::class.java, ApplicationContextResolver(mockk<Context>())) }

        assertSame(appContext, registry.applicationContext(defaultKey))
    }

    @Test
    fun valuesTheSdkDoesNotOwnStillComeFromAppResolvers() {
        val registry = NativeRegistry.withSdkDefaults()
        val custom = InMemoryStorage()
        registry.addResolver(RNStorage::class.java, CustomStorageResolver(custom))
        registry.addResolver(String::class.java, StubStringResolver(defaultKey, "the app's own default"))

        assertSame(custom, registry.storage(StorageOption.CUSTOM.value))
        assertEquals("the app's own default", registry.resolve(defaultKey, String::class.java))
    }

    // A registry built by the app owns nothing: it is a plain lookup.
    @Test
    fun aConstructedRegistryLetsAppResolversAnswerAnyKey() {
        val appStorage = InMemoryStorage()
        val registry = NativeRegistry()
        registry.addResolver(Any::class.java, CountingResolver(defaultKey, appStorage))

        assertSame(appStorage, registry.storage(defaultKey))
    }

    @Test
    fun aNestedDefaultStorageLookupGetsTheSdkStorageNeverTheApps() {
        val registry = NativeRegistry.withSdkDefaults()
        val sdkStorage = InMemoryStorage()
        registry.provideSdkResolver(RNStorage::class.java, StorageResolver(warn = {}) { sdkStorage })
        val nested = NestedDefaultLookupResolver(registry)
        registry.addResolver(RNStorage::class.java, nested)
        registry.addResolver(Any::class.java, CountingResolver(defaultKey, InMemoryStorage()))

        assertNotNull(registry.storage(StorageOption.CUSTOM.value))
        assertWritesTo(sdkStorage, nested.nestedDefault)
    }

    // endregion

    // region Which app resolvers answer a value the SDK owns

    @Test
    fun theProbeReportsEachAppResolverThatAnswersWithAValueOfTheKind() {
        val registry = NativeRegistry.withSdkDefaults()
        registry.addResolver(Any::class.java, CountingResolver(defaultKey, InMemoryStorage()))
        registry.addResolver(RNStorage::class.java, CustomStorageResolver(InMemoryStorage()))
        registry.addResolver(Any::class.java, CountingResolver(defaultKey, "not a storage"))

        val probes = registry.appResolversAnswering(RNStorage::class.java, defaultKey)

        assertEquals(listOf(ResolverProbe.Answered(CountingResolver::class.java.name)), probes)
    }

    @Test
    fun theProbeReportsAThrowingResolverByTypeAndGoesOnToTheNext() {
        val registry = NativeRegistry.withSdkDefaults()
        registry.addResolver(Any::class.java, CountingResolver(defaultKey, InMemoryStorage()))
        registry.addResolver(Any::class.java, ThrowingResolver())

        val probes = registry.appResolversAnswering(RNStorage::class.java, defaultKey)

        assertEquals(
            listOf(
                ResolverProbe.Threw(ThrowingResolver::class.java.name, IllegalStateException::class.java.name),
                ResolverProbe.Answered(CountingResolver::class.java.name),
            ),
            probes,
        )
    }

    @Test
    fun theProbeNeverAsksTheSdksOwnResolvers() {
        val registry = NativeRegistry.withSdkDefaults()
        val sdk = CountingStorageResolver()
        registry.provideSdkResolver(RNStorage::class.java, sdk)

        assertEquals(emptyList<ResolverProbe>(), registry.appResolversAnswering(RNStorage::class.java, defaultKey))
        assertEquals(0, sdk.asked)
    }

    // endregion

    // region A resolver is asked only about the kind it serves

    // A key-store resolver that throws on keys it doesn't know can't break a storage lookup: it isn't asked.
    @Test
    fun aTypedResolverIsNeverAskedAboutAnUnrelatedKind() {
        val registry = NativeRegistry()
        val custom = InMemoryStorage()
        val keyStores = ThrowingKeyStoreResolver()
        registry.addResolver(RNStorage::class.java, CustomStorageResolver(custom))
        registry.addResolver(KeyStore::class.java, keyStores)

        assertSame(custom, registry.storage(StorageOption.CUSTOM.value))
        assertEquals(0, keyStores.asked)
    }

    @Test
    fun aResolverRegisteredForAnyIsAskedAboutEveryKind() {
        val registry = NativeRegistry()
        val custom = InMemoryStorage()
        val catchAll = CountingResolver(StorageOption.CUSTOM.value, custom)
        registry.addResolver(Any::class.java, catchAll)

        assertSame(custom, registry.storage(StorageOption.CUSTOM.value))
        assertNull(registry.keyStore(StorageOption.CUSTOM.value))
        assertNull(registry.currentTimeMillisProvider(StorageOption.CUSTOM.value))
        assertEquals(3, catchAll.asked)
    }

    @Test
    fun aResolverRegisteredForAnImplementationServesItsInterface() {
        val registry = NativeRegistry()
        val custom = InMemoryStorage()
        registry.addResolver(InMemoryStorage::class.java, ConcreteStorageResolver(custom))

        assertSame(custom, registry.storage(StorageOption.CUSTOM.value))
    }

    @Test
    fun replacingATypedResolverRemovesTheEarlierOnesOfItsClassOnly() {
        val registry = NativeRegistry()
        val kept = InMemoryStorage()
        registry.addResolver(InMemoryStorage::class.java, ConcreteStorageResolver(kept))
        registry.addResolver(RNStorage::class.java, CustomStorageResolver(InMemoryStorage()))
        registry.addResolver(RNStorage::class.java, CustomStorageResolver(InMemoryStorage()))

        registry.replaceResolver(RNStorage::class.java, CustomStorageResolver(null))

        assertSame(kept, registry.storage(StorageOption.CUSTOM.value))
    }

    // Replacement goes by the resolver's class, whatever kind the earlier ones were registered for.
    @Test
    fun replacingATypedResolverAlsoRemovesItsClassRegisteredForAnotherKind() {
        val registry = NativeRegistry()
        registry.addResolver(RNStorage::class.java, CustomValueResolver<RNStorage>(InMemoryStorage()))
        val clock = CurrentTimeMillisProvider { 42L }

        registry.replaceResolver(CurrentTimeMillisProvider::class.java, CustomValueResolver(clock))

        assertNull(registry.storage(StorageOption.CUSTOM.value))
        assertSame(clock, registry.currentTimeMillisProvider(StorageOption.CUSTOM.value))
    }

    // The deprecated registration keeps its behaviour until it is removed: asked about every kind, so a
    // key-store resolver that throws on unknown keys still fails a storage lookup.
    @Suppress("DEPRECATION")
    @Test
    fun aKindLessResolverIsStillAskedAboutEveryKindAndItsFailureStillFailsACustomLookup() {
        val registry = NativeRegistry()
        val kindLess = CountingResolver("none", "none")
        registry.addResolver(RNStorage::class.java, CustomStorageResolver(InMemoryStorage()))
        registry.addResolver(kindLess)

        assertNotNull(registry.storage(StorageOption.CUSTOM.value))
        assertNull(registry.keyStore(StorageOption.CUSTOM.value))
        assertEquals(2, kindLess.asked)

        registry.addResolver(ThrowingKeyStoreResolver())

        assertThrows(IllegalStateException::class.java) { registry.storage(StorageOption.CUSTOM.value) }
    }

    // The deprecated replacement keeps its behaviour too: it removes the earlier resolvers of its class, whatever
    // kind they were registered for, and serves any kind.
    @Suppress("DEPRECATION")
    @Test
    fun aKindLessReplacementStillRemovesTheEarlierOnesOfItsClassAndServesAnyKind() {
        val registry = NativeRegistry()
        registry.addResolver(RNStorage::class.java, CustomValueResolver<RNStorage>(InMemoryStorage()))
        val clock = CurrentTimeMillisProvider { 42L }

        registry.replaceResolver(CustomValueResolver(clock))

        assertNull(registry.storage(StorageOption.CUSTOM.value))
        assertSame(clock, registry.currentTimeMillisProvider(StorageOption.CUSTOM.value))
    }

    @Test
    fun theProbeSkipsTypedResolversOfUnrelatedKinds() {
        val registry = NativeRegistry.withSdkDefaults()
        val keyStores = ThrowingKeyStoreResolver()
        registry.addResolver(KeyStore::class.java, keyStores)

        assertEquals(emptyList<ResolverProbe>(), registry.appResolversAnswering(RNStorage::class.java, defaultKey))
        assertEquals(0, keyStores.asked)
    }

    // Locks the public contract: only the kind-less registration calls are deprecated.
    @Test
    fun onlyTheKindLessRegistrationCallsAreDeprecated() {
        val deprecation =
            NativeRegistry::class.java.methods
                .filter { it.name == "addResolver" || it.name == "replaceResolver" }
                .associate { method ->
                    val parameters = method.parameterTypes.joinToString { it.simpleName }
                    "${method.name}($parameters)" to method.isAnnotationPresent(Deprecated::class.java)
                }

        assertEquals(
            mapOf(
                "addResolver(Resolver)" to true,
                "replaceResolver(Resolver)" to true,
                "addResolver(Class, Resolver)" to false,
                "replaceResolver(Class, Resolver)" to false,
            ),
            deprecation,
        )
    }

    // endregion

    @Test
    fun concurrentAccess() {
        val registry = NativeRegistry()
        val iterations = 1000
        val executor = Executors.newFixedThreadPool(8)
        val latch = CountDownLatch(iterations)

        repeat(iterations) { i ->
            executor.submit {
                try {
                    if (i % 2 == 0) {
                        registry.addResolver(String::class.java, StubStringResolver("key-$i", "val-$i"))
                    } else {
                        registry.resolve("key-$i", String::class.java)
                    }
                } finally {
                    latch.countDown()
                }
            }
        }

        latch.await()
        executor.shutdown()
        // If we reach here without crashing, concurrent access is safe.
    }
}

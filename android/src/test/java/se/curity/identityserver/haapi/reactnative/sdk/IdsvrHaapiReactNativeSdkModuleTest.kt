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
import android.os.Parcel
import expo.modules.kotlin.exception.CodedException
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import se.curity.identityserver.haapi.android.driver.DpopKeyPolicy
import se.curity.identityserver.haapi.android.driver.DpopTokenBindingConfiguration
import se.curity.identityserver.haapi.android.driver.HaapiLogger
import se.curity.identityserver.haapi.android.driver.internal.DpopHelper
import se.curity.identityserver.haapi.android.driver.internal.HaapiUnrecoverableException
import se.curity.identityserver.haapi.android.sdk.HaapiAccessor
import se.curity.identityserver.haapi.android.sdk.HaapiConfigurable
import se.curity.identityserver.haapi.android.sdk.HaapiManager
import se.curity.identityserver.haapi.android.sdk.HaapiManagerAccessor
import se.curity.identityserver.haapi.android.sdk.OAuthAccessor
import se.curity.identityserver.haapi.android.sdk.OAuthTokenManager
import se.curity.identityserver.haapi.android.sdk.models.actions.FormActionModel
import se.curity.identityserver.haapi.reactnative.sdk.RNStorage
import se.curity.identityserver.haapi.reactnative.sdk.configurations.AndroidTokenBindingConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.AndroidTokenBoundConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.KeyPairAlgorithmConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.RNDpopKeyPolicy
import se.curity.identityserver.haapi.reactnative.sdk.configurations.RNHaapiConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.StorageOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.TokenBindingKind
import se.curity.identityserver.haapi.reactnative.sdk.internal.HaapiAccessorFactoryProvider
import se.curity.identityserver.haapi.reactnative.sdk.internal.HaapiAccessorStore
import se.curity.identityserver.haapi.reactnative.sdk.internal.HaapiFlowInvoker
import se.curity.identityserver.haapi.reactnative.sdk.internal.HaapiResponseMapping
import se.curity.identityserver.haapi.reactnative.sdk.internal.InMemorySharedPreferences
import se.curity.identityserver.haapi.reactnative.sdk.internal.OAuthTokenInvoker
import se.curity.identityserver.haapi.reactnative.sdk.internal.RNHaapiManagerBridge
import se.curity.identityserver.haapi.reactnative.sdk.internal.RNOAuthTokenManagerBridge
import se.curity.identityserver.haapi.reactnative.sdk.internal.StorageResolver
import se.curity.identityserver.haapi.reactnative.sdk.internal.softwareKeyName
import se.curity.identityserver.haapi.reactnative.sdk.internal.storedSoftwareKeyPair
import se.curity.identityserver.haapi.reactnative.sdk.logging.RNLogLevel
import se.curity.identityserver.haapi.reactnative.sdk.logging.RNLoggerConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.logging.RNModuleLogger
import se.curity.identityserver.haapi.reactnative.sdk.representations.RNFormActionModelRecord
import se.curity.identityserver.haapi.reactnative.sdk.representations.RNHaapiResponseRecord
import se.curity.identityserver.haapi.reactnative.sdk.representations.RNLinkRecord
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// Module-level integration tests for the accessor lifecycle.
//
// Coverage strategy:
//   - Init goes through the real `handleInitializeForHaapi` /
//     `handleInitializeForOAuth` code paths, using a MockK [HaapiAccessor] /
//     [OAuthAccessor] returned by a stub [HaapiAccessorFactoryProvider]. The
//     bridge wiring reads `haapiManager` / `oAuthTokenManager` from the
//     accessor — both are MockK final-class stubs (relaxed) since the SDK
//     constructors are `internal`.
//   - Handler routing opens entries directly in the store, with bridges over
//     MockK invokers and mappings, so each call's accessor id can be traced.
//   - Unknown-id paths call handlers with an id the store never issued.
//   - Same-identity paths complete a first init (or open an entry), then call
//     a second init with the same `keyStoreAlias`, which the store refuses
//     before anything is built.
//
// All errors thrown from handlers are asserted to be
// [HaapiAccessorBridgeException] with the expected stable code from
// [HaapiAccessorStore]. JS callers will see the same code on `error.code`
// — that's the contract HSRN-22 builds on.

// region Hand-rolled fakes

private class FakeOAuthAccessor : OAuthAccessor {
    override val oAuthTokenManager: OAuthTokenManager
        get() = throw UnsupportedOperationException(
            "FakeOAuthAccessor.oAuthTokenManager is not available in JVM unit tests.",
        )

    override fun describeContents(): Int = 0

    override fun writeToParcel(
        dest: Parcel,
        flags: Int,
    ) = throw UnsupportedOperationException("FakeOAuthAccessor is not parcelable in tests.")
}

/**
 * An app resolver answering the SDK-owned default clock key on the shared registry; `active = false` makes it
 * answer nothing once a test is done (one instance at a time, through `replaceResolver`).
 */
private class ConflictingClockResolver : Resolver<CurrentTimeMillisProvider> {
    @Volatile var active = true

    override fun resolve(key: String): CurrentTimeMillisProvider? =
        CurrentTimeMillisProvider { 42L }.takeIf { active && key == "default" }
}

/** An app resolver that breaks the contract by throwing for every key while active. */
private class ThrowingAppResolver : Resolver<Any> {
    @Volatile var active = true

    override fun resolve(key: String): Any? = if (active) throw IllegalStateException("s3cr3t-failure") else null
}

/** An app resolver left unfinished: while active, every key fails it with an error, not an exception. */
private class UnfinishedAppResolver : Resolver<CurrentTimeMillisProvider> {
    @Volatile var active = true

    override fun resolve(key: String): CurrentTimeMillisProvider? = if (active) TODO("not written yet") else null
}

/** An app resolver that answers only `"custom"`, as the documented setup does. */
private class CustomOnlyResolver : Resolver<CurrentTimeMillisProvider> {
    @Volatile var active = true

    override fun resolve(key: String): CurrentTimeMillisProvider? =
        CurrentTimeMillisProvider { 7L }.takeIf { active && key == "custom" }
}

/** The app's own in-memory storage, served for both `"custom"` and `"default"` while active. */
private class AppStorageResolver : Resolver<RNStorage> {
    @Volatile var active = true
    val values = mutableMapOf<String, String>()

    private val storage =
        object : RNStorage {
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

    override fun resolve(key: String): RNStorage? =
        storage.takeIf { active && (key == StorageOption.CUSTOM.value || key == StorageOption.DEFAULT.value) }
}

// endregion

class IdsvrHaapiReactNativeSdkModuleTest {
    private lateinit var module: IdsvrHaapiReactNativeSdkModule
    private lateinit var store: HaapiAccessorStore
    private lateinit var factoryProvider: HaapiAccessorFactoryProvider
    private lateinit var mockContext: Context
    private val closedAccessors = mutableListOf<HaapiAccessor>()

    @Before
    fun setUp() {
        closedAccessors.clear()
        mockContext = mockk(relaxed = true)
        factoryProvider = mockk()
        store = HaapiAccessorStore(closeHaapi = { closedAccessors.add(it) })
        module = newModule().apply { haapiBuildLock = Mutex() }
    }

    /** A module wired to this test's store and factory, with the app-wide HAAPI build lock. */
    private fun newModule(): IdsvrHaapiReactNativeSdkModule =
        IdsvrHaapiReactNativeSdkModule().apply {
            this.factoryProvider = this@IdsvrHaapiReactNativeSdkModuleTest.factoryProvider
            this.accessorStore = store
            this.applicationContextProvider = { mockContext }
            this.coroutineContextProvider = { Dispatchers.Unconfined }
            // Stub the logger — production sends through `appContext`, which
            // is uninitialized without a live Expo runtime.
            this.log = mockk<RNModuleLogger>(relaxed = true)
        }

    private val conflictingClock = ConflictingClockResolver()
    private val throwingResolver = ThrowingAppResolver()
    private val customOnly = CustomOnlyResolver()
    private val appStorage = AppStorageResolver()
    private val unfinished = UnfinishedAppResolver()

    @After
    fun deactivateAppResolvers() {
        conflictingClock.active = false
        throwingResolver.active = false
        customOnly.active = false
        appStorage.active = false
        unfinished.active = false
    }

    private fun makeMockHaapiAccessor(): HaapiAccessor =
        mockk<HaapiAccessor>(relaxed = true) {
            every { haapiManager } returns mockk<HaapiManager>(relaxed = true)
            every { oAuthTokenManager } returns mockk<OAuthTokenManager>(relaxed = true)
        }

    private fun makeMockOAuthAccessor(): OAuthAccessor =
        mockk<OAuthAccessor>(relaxed = true) {
            every { oAuthTokenManager } returns mockk<OAuthTokenManager>(relaxed = true)
        }

    /** A HAAPI accessor whose bridges can't be wired: its manager fails when asked for its configuration. */
    private fun haapiAccessorFailingToWire(manager: HaapiManager = mockk(relaxed = true)): HaapiAccessor {
        every { manager.haapiConfiguration } throws IllegalStateException("boom")
        return mockk(relaxed = true) {
            every { haapiManager } returns manager
            every { oAuthTokenManager } returns mockk<OAuthTokenManager>(relaxed = true)
        }
    }

    private fun assertBridgeError(
        block: () -> Unit,
        expectedCode: String,
        expectedCategory: String? = null,
    ) {
        try {
            block()
            fail("Expected CodedException with code $expectedCode, got success.")
        } catch (e: CodedException) {
            assertNormalizedEnvelope(e, expectedCode, expectedCategory)
        }
    }

    private suspend fun assertSuspendingBridgeError(
        block: suspend () -> Unit,
        expectedCode: String,
        expectedCategory: String? = null,
    ) {
        try {
            block()
            fail("Expected CodedException with code $expectedCode, got success.")
        } catch (e: CodedException) {
            assertNormalizedEnvelope(e, expectedCode, expectedCategory)
        }
    }

    private fun assertNormalizedEnvelope(
        error: CodedException,
        expectedCode: String,
        expectedCategory: String? = null,
    ) {
        assertEquals(expectedCode, error.code)
        assertTrue(error.message?.contains("INIT_FAILED") != true)
        val envelope = decodeEnvelope(error)
        assertEquals(expectedCode, envelope.getString("code"))
        if (expectedCategory != null) {
            assertEquals(expectedCategory, envelope.getString("category"))
        }
    }

    private fun decodeEnvelope(error: CodedException): JSONObject {
        val message = requireNotNull(error.message) { "Expected normalized envelope message." }
        val prefix = "HAAPI_ERROR_V1::"
        assertTrue("Expected normalized envelope prefix.", message.startsWith(prefix))
        return JSONObject(message.removePrefix(prefix))
    }

    /** A configuration for [alias] — the Android identity the store keys accessors on. */
    private fun config(alias: String = "account-a") =
        RNHaapiConfigurationRecord().apply { androidConfig.keyStoreAlias = alias }

    /**
     * Opens an accessor directly in the store — for handler tests that need specific bridges, or an
     * identity already taken, without a build.
     */
    private fun openInStore(
        identity: String,
        accessor: HaapiManagerAccessor = makeMockHaapiAccessor(),
        flowBridge: RNHaapiManagerBridge? = null,
        oauthBridge: RNOAuthTokenManagerBridge = RNOAuthTokenManagerBridge(mockk(relaxed = true)),
    ): String =
        store.reserve(identity).also { store.commit(it, HaapiAccessorStore.Entry(accessor, flowBridge, oauthBridge)) }

    /** A flow invoker answering every call with a relaxed response. */
    private fun countingFlowInvoker(): HaapiFlowInvoker =
        mockk {
            coEvery { start() } returns mockk(relaxed = true)
            coEvery { submitForm(any(), any()) } returns mockk(relaxed = true)
        }

    /** A mapping reporting [formActions] as what each step offered, so a `start()` seeds the flow cache. */
    private fun seedingMapping(formActions: List<FormActionModel> = emptyList()): HaapiResponseMapping =
        mockk {
            every { collectedFormActionModels } returns formActions
            every { collectedLinks } returns emptyList()
            every { convert(any()) } returns RNHaapiResponseRecord()
        }

    private fun submitAction(): FormActionModel =
        mockk {
            every { href } returns "/submit"
            every { method } returns "POST"
        }

    private fun formRecord() =
        RNFormActionModelRecord().apply {
            href = "/submit"
            method = "POST"
        }

    // region Lifecycle — happy path

    @Test
    fun `initializeForHaapi happy returns an id whose accessor has both bridges`() =
        runTest {
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns makeMockHaapiAccessor()

            val id = module.handleInitializeForHaapi(config())

            assertNotNull(store.requireHaapi(id))
            assertNotNull(store.requireOAuth(id))
        }

    @Test
    fun `initializeForOAuth happy returns an id whose accessor has only the OAuth bridge`() =
        runTest {
            every { factoryProvider.createForOAuth(any(), any()) } returns makeMockOAuthAccessor()

            val id = module.handleInitializeForOAuth(config())

            assertNotNull(store.requireOAuth(id))
            assertSuspendingBridgeError(
                block = { module.handleStart(id) },
                expectedCode = HaapiAccessorStore.ERROR_WRONG_KIND,
            )
        }

    @Test
    fun `initializeForHaapi build failure is normalized and not INIT_FAILED`() =
        runTest {
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } throws IllegalStateException("boom")

            assertSuspendingBridgeError(
                block = { module.handleInitializeForHaapi(config()) },
                expectedCode = "HAAPI_UNEXPECTED",
                expectedCategory = "unexpected",
            )
        }

    @Test
    fun `initializeForOAuth build failure is normalized and not INIT_FAILED`() =
        runTest {
            every { factoryProvider.createForOAuth(any(), any()) } throws IllegalStateException("boom")

            assertSuspendingBridgeError(
                block = { module.handleInitializeForOAuth(config()) },
                expectedCode = "HAAPI_UNEXPECTED",
                expectedCategory = "unexpected",
            )
        }

    // endregion

    // region Same identity is refused before anything is built (HSRN-42 order)

    @Test
    fun `initializeForHaapi with the identity of an open HAAPI accessor throws ALREADY_INITIALIZED`() =
        runTest {
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns makeMockHaapiAccessor()
            module.handleInitializeForHaapi(config("account-a"))

            assertSuspendingBridgeError(
                block = { module.handleInitializeForHaapi(config("account-a")) },
                expectedCode = HaapiAccessorStore.ERROR_ALREADY_INITIALIZED,
            )

            coVerify(exactly = 1) { factoryProvider.createForHaapi(any(), any(), any()) }
        }

    @Test
    fun `initializeForOAuth with the identity of an open OAuth accessor throws ALREADY_INITIALIZED`() =
        runTest {
            every { factoryProvider.createForOAuth(any(), any()) } returns makeMockOAuthAccessor()
            module.handleInitializeForOAuth(config("account-a"))

            assertSuspendingBridgeError(
                block = { module.handleInitializeForOAuth(config("account-a")) },
                expectedCode = HaapiAccessorStore.ERROR_ALREADY_INITIALIZED,
            )

            verify(exactly = 1) { factoryProvider.createForOAuth(any(), any()) }
        }

    @Test
    fun `initializeForOAuth with the identity of an open HAAPI accessor throws ALREADY_INITIALIZED`() =
        runTest {
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns makeMockHaapiAccessor()
            every { factoryProvider.createForOAuth(any(), any()) } returns makeMockOAuthAccessor()
            module.handleInitializeForHaapi(config("account-a"))

            assertSuspendingBridgeError(
                block = { module.handleInitializeForOAuth(config("account-a")) },
                expectedCode = HaapiAccessorStore.ERROR_ALREADY_INITIALIZED,
            )

            verify(exactly = 0) { factoryProvider.createForOAuth(any(), any()) }
        }

    @Test
    fun `initializeForHaapi with the identity of an open OAuth accessor throws ALREADY_INITIALIZED`() =
        runTest {
            every { factoryProvider.createForOAuth(any(), any()) } returns makeMockOAuthAccessor()
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns makeMockHaapiAccessor()
            module.handleInitializeForOAuth(config("account-a"))

            assertSuspendingBridgeError(
                block = { module.handleInitializeForHaapi(config("account-a")) },
                expectedCode = HaapiAccessorStore.ERROR_ALREADY_INITIALIZED,
            )

            coVerify(exactly = 0) { factoryProvider.createForHaapi(any(), any(), any()) }
        }

    // endregion

    // region Reservation ordering (HSRN-42)

    /**
     * A failed build must hand its identity back, so the next initialization with it is not refused
     * against a reservation nobody owns any more.
     */
    @Test
    fun `initializeForHaapi after a build failure can initialize again`() =
        runTest {
            val accessor = makeMockHaapiAccessor()
            var firstCall = true
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } coAnswers {
                if (firstCall) {
                    firstCall = false
                    throw IllegalStateException("boom")
                }
                accessor
            }

            assertSuspendingBridgeError(
                block = { module.handleInitializeForHaapi(config()) },
                expectedCode = "HAAPI_UNEXPECTED",
            )
            val id = module.handleInitializeForHaapi(config())

            assertNotNull("a failed build must not block its identity", store.requireHaapi(id))
        }

    /**
     * A teardown while a build is in flight drops its reservation: the JS context that asked is gone,
     * so what the build made is closed, not kept open with no owner.
     */
    @Test
    fun `initializeForHaapi torn down mid-build closes the accessor it built`() =
        runTest {
            val builtHaapiManager = mockk<HaapiManager>(relaxed = true)
            val built =
                mockk<HaapiAccessor>(relaxed = true) {
                    every { haapiManager } returns builtHaapiManager
                    every { oAuthTokenManager } returns mockk<OAuthTokenManager>(relaxed = true)
                }
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } coAnswers {
                store.clear()
                built
            }

            assertSuspendingBridgeError(
                block = { module.handleInitializeForHaapi(config()) },
                expectedCode = HaapiAccessorStore.ERROR_NOT_INITIALIZED,
            )

            verify(exactly = 1) { builtHaapiManager.close() }
            store.reserve("account-a")
        }

    /**
     * A teardown while an init waits for another's build: once that build ends, the waiting init fails
     * without building, so a reloaded context's first init doesn't wait behind a build nobody can use.
     */
    @Test
    fun `initializeForHaapi torn down while waiting for a build fails without building`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } coAnswers {
                if (++calls == 1) gate.await()
                makeMockHaapiAccessor()
            }

            val first =
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { module.handleInitializeForHaapi(config("account-a")) }
                }
            val second =
                async(start = CoroutineStart.UNDISPATCHED) {
                    assertSuspendingBridgeError(
                        block = { module.handleInitializeForHaapi(config("account-b")) },
                        expectedCode = HaapiAccessorStore.ERROR_NOT_INITIALIZED,
                    )
                }
            assertEquals("B does not build while A's build runs", 1, calls)

            module.handleCloseAll()
            gate.complete(Unit)

            first.await()
            second.await()
            assertEquals("only A built", 1, calls)
        }

    /** The same for an OAuth-only init, which builds no [HaapiManager] to close: it rejects and keeps nothing. */
    @Test
    fun `initializeForOAuth torn down mid-build rejects and frees its identity`() =
        runTest {
            var calls = 0
            every { factoryProvider.createForOAuth(any(), any()) } answers {
                if (++calls == 1) store.clear()
                makeMockOAuthAccessor()
            }

            assertSuspendingBridgeError(
                block = { module.handleInitializeForOAuth(config()) },
                expectedCode = HaapiAccessorStore.ERROR_NOT_INITIALIZED,
            )

            assertNotNull(store.requireOAuth(module.handleInitializeForOAuth(config())))
        }

    /** Wiring what was built into its bridges can fail too; that init gives back as much as a failed build. */
    @Test
    fun `initializeForHaapi failing to wire its bridges frees its identity and closes what it built`() =
        runTest {
            val builtHaapiManager = mockk<HaapiManager>(relaxed = true)
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returnsMany
                listOf(haapiAccessorFailingToWire(builtHaapiManager), makeMockHaapiAccessor())

            assertSuspendingBridgeError(
                block = { module.handleInitializeForHaapi(config()) },
                expectedCode = "HAAPI_UNEXPECTED",
            )

            verify(exactly = 1) { builtHaapiManager.close() }
            assertNotNull(store.requireHaapi(module.handleInitializeForHaapi(config())))
        }

    @Test
    fun `initializeForOAuth failing to wire its bridge frees its identity`() =
        runTest {
            val unwirable =
                mockk<OAuthAccessor>(relaxed = true) {
                    every { oAuthTokenManager } throws IllegalStateException("boom")
                }
            every { factoryProvider.createForOAuth(any(), any()) } returnsMany
                listOf(unwirable, makeMockOAuthAccessor())

            assertSuspendingBridgeError(
                block = { module.handleInitializeForOAuth(config()) },
                expectedCode = "HAAPI_UNEXPECTED",
            )

            assertNotNull(store.requireOAuth(module.handleInitializeForOAuth(config())))
        }

    /** A JVM Error reaches the caller like any failure, so it must give the identity back like one. */
    @Test
    fun `initializeForHaapi failing with an Error frees its identity`() =
        runTest {
            var calls = 0
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } coAnswers {
                if (++calls == 1) throw NoClassDefFoundError("boom")
                makeMockHaapiAccessor()
            }

            assertSuspendingBridgeError(
                block = { module.handleInitializeForHaapi(config()) },
                expectedCode = "HAAPI_UNEXPECTED",
            )

            assertNotNull(store.requireHaapi(module.handleInitializeForHaapi(config())))
        }

    @Test
    fun `initializeForOAuth failing with an Error frees its identity`() =
        runTest {
            var calls = 0
            every { factoryProvider.createForOAuth(any(), any()) } answers {
                if (++calls == 1) throw NoClassDefFoundError("boom")
                makeMockOAuthAccessor()
            }

            assertSuspendingBridgeError(
                block = { module.handleInitializeForOAuth(config()) },
                expectedCode = "HAAPI_UNEXPECTED",
            )

            assertNotNull(store.requireOAuth(module.handleInitializeForOAuth(config())))
        }

    // endregion

    // region Unknown ids and wrong kind

    @Test
    fun `every handler with an unknown id throws NOT_INITIALIZED`() =
        runTest {
            val unknown = "never-issued"
            val calls: List<suspend () -> Unit> =
                listOf(
                    { module.handleStart(unknown) },
                    { module.handleSubmitForm(unknown, formRecord(), emptyMap()) },
                    { module.handleFollowLink(unknown, RNLinkRecord()) },
                    { module.handleOAuthFetchAccessToken(unknown, "abc", null) },
                    { module.handleOAuthRefreshAccessToken(unknown, "rt", null) },
                    { module.handleOAuthRevokeAccessToken(unknown, "tok") },
                    { module.handleOAuthRevokeRefreshToken(unknown, "tok") },
                    { module.handleOAuthCreateDpopProof(unknown, "at", "GET", "https://api.example.com/orders", null) },
                )
            calls.forEach { call ->
                assertSuspendingBridgeError(block = call, expectedCode = HaapiAccessorStore.ERROR_NOT_INITIALIZED)
            }
        }

    @Test
    fun `flow calls with an OAuth-only accessor's id throw WRONG_KIND`() =
        runTest {
            val id = openInStore("account-a", accessor = FakeOAuthAccessor())

            assertSuspendingBridgeError(
                block = { module.handleStart(id) },
                expectedCode = HaapiAccessorStore.ERROR_WRONG_KIND,
            )
            assertSuspendingBridgeError(
                block = { module.handleSubmitForm(id, formRecord(), emptyMap()) },
                expectedCode = HaapiAccessorStore.ERROR_WRONG_KIND,
            )
        }

    // endregion

    // region Several accessors

    @Test
    fun `initializeForHaapi with distinct aliases opens two accessors with distinct ids`() =
        runTest {
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returnsMany
                listOf(makeMockHaapiAccessor(), makeMockHaapiAccessor())

            val first = module.handleInitializeForHaapi(config("account-a"))
            val second = module.handleInitializeForHaapi(config("account-b"))

            assertNotEquals(first, second)
            assertNotSame(
                "each accessor has its own flow bridge",
                store.requireHaapi(first),
                store.requireHaapi(second),
            )
            assertNotSame(
                "each accessor has its own OAuth bridge",
                store.requireOAuth(first),
                store.requireOAuth(second),
            )
        }

    @Test
    fun `interleaved flow calls on two accessors reach each accessor's own invoker`() =
        runTest {
            val firstInvoker = countingFlowInvoker()
            val secondInvoker = countingFlowInvoker()
            val first =
                openInStore(
                    "account-a",
                    flowBridge = RNHaapiManagerBridge(firstInvoker, seedingMapping(listOf(submitAction()))),
                )
            val second =
                openInStore(
                    "account-b",
                    flowBridge = RNHaapiManagerBridge(secondInvoker, seedingMapping(listOf(submitAction()))),
                )

            module.handleStart(first)
            module.handleStart(second)
            module.handleSubmitForm(first, formRecord(), emptyMap())
            module.handleSubmitForm(second, formRecord(), emptyMap())
            module.handleSubmitForm(first, formRecord(), emptyMap())

            coVerify(exactly = 1) { firstInvoker.start() }
            coVerify(exactly = 1) { secondInvoker.start() }
            coVerify(exactly = 2) { firstInvoker.submitForm(any(), any()) }
            coVerify(exactly = 1) { secondInvoker.submitForm(any(), any()) }
        }

    /**
     * Each accessor keeps its own flow cache: an action one flow offered is unknown to another, and the
     * refusal leaves the first flow untouched.
     */
    @Test
    fun `a form action from one flow is a cache miss on another`() =
        runTest {
            val firstInvoker = countingFlowInvoker()
            val secondInvoker = countingFlowInvoker()
            val first =
                openInStore(
                    "account-a",
                    flowBridge = RNHaapiManagerBridge(firstInvoker, seedingMapping(listOf(submitAction()))),
                )
            val second = openInStore("account-b", flowBridge = RNHaapiManagerBridge(secondInvoker, seedingMapping()))
            module.handleStart(first)
            module.handleStart(second)

            assertSuspendingBridgeError(
                block = { module.handleSubmitForm(second, formRecord(), emptyMap()) },
                expectedCode = HaapiAccessorStore.ERROR_FLOW_CACHE_MISS,
            )
            module.handleSubmitForm(first, formRecord(), emptyMap())

            coVerify(exactly = 0) { secondInvoker.submitForm(any(), any()) }
            coVerify(exactly = 1) { firstInvoker.submitForm(any(), any()) }
        }

    @Test
    fun `token calls on an OAuth accessor beside a HAAPI accessor reach each accessor's own invoker`() =
        runTest {
            val haapiInvoker = mockk<OAuthTokenInvoker>(relaxed = true)
            val oauthInvoker = mockk<OAuthTokenInvoker>(relaxed = true)
            val haapi =
                openInStore(
                    "account-a",
                    flowBridge = RNHaapiManagerBridge(countingFlowInvoker(), seedingMapping()),
                    oauthBridge = RNOAuthTokenManagerBridge(haapiInvoker),
                )
            val oauth =
                openInStore(
                    "account-b",
                    accessor = FakeOAuthAccessor(),
                    oauthBridge = RNOAuthTokenManagerBridge(oauthInvoker),
                )

            runCatching { module.handleOAuthRefreshAccessToken(oauth, "stored-rt", null) }
            runCatching { module.handleOAuthRefreshAccessToken(oauth, "stored-rt", null) }
            runCatching { module.handleOAuthRefreshAccessToken(haapi, "fresh-rt", null) }

            coVerify(exactly = 2) { oauthInvoker.refreshAccessToken("stored-rt", null) }
            coVerify(exactly = 1) { haapiInvoker.refreshAccessToken("fresh-rt", null) }
            coVerify(exactly = 0) { haapiInvoker.refreshAccessToken("stored-rt", any()) }
        }

    /**
     * The native SDK runs one attestation check at a time, app-wide, so HAAPI accessors are built one at a
     * time: B's build starts only once A's has ended, and then both are open.
     */
    @Test
    fun `initializeForHaapi for another identity builds only after a build in flight ends`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } coAnswers {
                if (++calls == 1) gate.await()
                makeMockHaapiAccessor()
            }

            val first =
                async(start = CoroutineStart.UNDISPATCHED) { module.handleInitializeForHaapi(config("account-a")) }
            val second =
                async(start = CoroutineStart.UNDISPATCHED) { module.handleInitializeForHaapi(config("account-b")) }
            assertEquals("B does not build while A's build runs", 1, calls)

            gate.complete(Unit)
            assertNotNull(store.requireHaapi(first.await()))
            assertNotNull(store.requireHaapi(second.await()))
            assertEquals(2, calls)
        }

    /** A build that fails still lets the initialization waiting behind it build. */
    @Test
    fun `initializeForHaapi waiting behind a build that fails still opens`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } coAnswers {
                if (++calls == 1) {
                    gate.await()
                    throw IllegalStateException("A's build fails")
                }
                makeMockHaapiAccessor()
            }

            val first =
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { module.handleInitializeForHaapi(config("account-a")) }
                }
            val second =
                async(start = CoroutineStart.UNDISPATCHED) { module.handleInitializeForHaapi(config("account-b")) }
            gate.complete(Unit)

            assertTrue(first.await().isFailure)
            assertNotNull(store.requireHaapi(second.await()))
        }

    /**
     * The wait is app-wide, like the native check: an init in a reloaded JS context (a new module instance)
     * waits for a build the old context still runs.
     */
    @Test
    fun `initializeForHaapi on another module instance waits for a build in flight`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } coAnswers {
                if (++calls == 1) gate.await()
                makeMockHaapiAccessor()
            }
            val old = newModule()
            val reloaded = newModule()

            val first =
                async(start = CoroutineStart.UNDISPATCHED) { old.handleInitializeForHaapi(config("account-a")) }
            val second =
                async(start = CoroutineStart.UNDISPATCHED) { reloaded.handleInitializeForHaapi(config("account-b")) }
            assertEquals("the reloaded context does not build while the old one's build runs", 1, calls)

            gate.complete(Unit)
            first.await()
            second.await()
            assertEquals(2, calls)
        }

    /** OAuth-only accessors run no attestation check, so their initialization does not wait for a HAAPI build. */
    @Test
    fun `initializeForOAuth completes while a HAAPI build is in flight`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } coAnswers {
                gate.await()
                makeMockHaapiAccessor()
            }
            every { factoryProvider.createForOAuth(any(), any()) } returns makeMockOAuthAccessor()

            val first =
                async(start = CoroutineStart.UNDISPATCHED) { module.handleInitializeForHaapi(config("account-a")) }
            val oauth = module.handleInitializeForOAuth(config("account-b"))
            assertNotNull("the OAuth-only accessor is open while A still builds", store.requireOAuth(oauth))

            gate.complete(Unit)
            assertNotNull(store.requireHaapi(first.await()))
        }

    // endregion

    // region DPoP proof

    @Test
    fun `oauthCreateDpopProof signs through the OAuth bridge of a HAAPI accessor`() =
        runTest {
            assertSignsThroughTheOAuthBridge(flowBridge = RNHaapiManagerBridge(countingFlowInvoker(), seedingMapping()))
        }

    @Test
    fun `oauthCreateDpopProof signs through the OAuth bridge of an OAuth-only accessor`() =
        runTest {
            assertSignsThroughTheOAuthBridge(flowBridge = null)
        }

    private suspend fun assertSignsThroughTheOAuthBridge(flowBridge: RNHaapiManagerBridge?) {
        val keys =
            KeyPairGenerator
                .getInstance(
                    "EC",
                ).apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair()
        val invoker = mockk<OAuthTokenInvoker>()
        coEvery { invoker.dpopHelper("at-1") } returns DpopHelper(keys, "ES256") { 1_761_200_000_000 }
        val id = openInStore("account-a", flowBridge = flowBridge, oauthBridge = RNOAuthTokenManagerBridge(invoker))

        val proof = module.handleOAuthCreateDpopProof(id, "at-1", "GET", "https://api.example.com/orders", null)

        assertEquals("a compact JWS", 3, requireNotNull(proof).split(".").size)
        coVerify(exactly = 1) { invoker.dpopHelper("at-1") }
        verify { module.log.info("oauthCreateDpopProof", any()) }
        verify(exactly = 0) { module.log.info(match { it.contains("at-1") || it.contains("api.example.com") }, any()) }
    }

    // endregion

    // region close

    @Test
    fun `close with an unknown id is a no-op`() {
        val id = openInStore("account-a")

        module.handleClose("never-issued")

        assertNotNull("closing an unknown id leaves open accessors alone", store.requireOAuth(id))
        assertTrue(closedAccessors.isEmpty())
    }

    @Test
    fun `close of a HAAPI accessor closes its HaapiManager and frees its identity`() =
        runTest {
            val accessor = makeMockHaapiAccessor()
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns accessor
            val id = module.handleInitializeForHaapi(config())

            module.handleClose(id)

            assertEquals(
                "closeHaapi closure should be invoked once with the stored accessor.",
                listOf(accessor),
                closedAccessors,
            )
            store.reserve("account-a")
        }

    @Test
    fun `close of an OAuth-only accessor frees its identity without invoking closeHaapi`() =
        runTest {
            every { factoryProvider.createForOAuth(any(), any()) } returns makeMockOAuthAccessor()
            val id = module.handleInitializeForOAuth(config())

            module.handleClose(id)

            assertTrue("closeHaapi must not be invoked for OAuth-only accessors.", closedAccessors.isEmpty())
            store.reserve("account-a")
        }

    // endregion

    // region Same identity: refusal details

    /** The error a suspending call threw, as JavaScript receives it. */
    private suspend fun thrownEnvelope(block: suspend () -> Unit): JSONObject {
        try {
            block()
        } catch (e: CodedException) {
            return decodeEnvelope(e)
        }
        fail("Expected a CodedException, got success.")
        throw IllegalStateException("unreachable")
    }

    /**
     * The same text on both platforms, naming the rule but never the identity an app chose — it may be an
     * account identifier.
     */
    @Test
    fun `a same-identity refusal explains the rule without naming the identity`() =
        runTest {
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns makeMockHaapiAccessor()
            every { factoryProvider.createForOAuth(any(), any()) } returns makeMockOAuthAccessor()
            module.handleInitializeForHaapi(config("user@example.com"))

            val envelope = thrownEnvelope { module.handleInitializeForOAuth(config("user@example.com")) }

            val recovery = envelope.getJSONObject("recovery")
            val action = recovery.getJSONObject("action")
            assertEquals(HaapiAccessorStore.ERROR_ALREADY_INITIALIZED, envelope.getString("code"))
            assertEquals("bridge", envelope.getString("category"))
            assertEquals(
                "An accessor with this identity is already open. Close it first, or give the new accessor its own " +
                    "identity (iOS name, Android keyStoreAlias).",
                envelope.getString("errorDescription"),
            )
            assertEquals("unrecoverable", recovery.getString("kind"))
            assertEquals("modifyConfiguration", action.getString("kind"))
            assertEquals(
                "Close the open accessor with this identity, or use a different iOS name / Android keyStoreAlias.",
                action.getString("reason"),
            )
            assertFalse(envelope.toString().contains("user@example.com"))
            verify(exactly = 0) { factoryProvider.createForOAuth(any(), any()) }
        }

    @Test
    fun `a call for an id that is not open explains that no accessor is open for it`() =
        runTest {
            val envelope = thrownEnvelope { module.handleStart("never-issued") }

            val recovery = envelope.getJSONObject("recovery")
            val action = recovery.getJSONObject("action")
            assertEquals(HaapiAccessorStore.ERROR_NOT_INITIALIZED, envelope.getString("code"))
            assertEquals(
                "No open accessor for this call. Call initializeForHaapi() or initializeForOAuth().",
                envelope.getString("errorDescription"),
            )
            assertEquals("unrecoverable", recovery.getString("kind"))
            assertEquals("modifyConfiguration", action.getString("kind"))
            assertEquals("Call initializeForHaapi() or initializeForOAuth() first.", action.getString("reason"))
        }

    @Test
    fun `a flow call on an OAuth-only accessor says the accessor is OAuth-only`() =
        runTest {
            every { factoryProvider.createForOAuth(any(), any()) } returns makeMockOAuthAccessor()
            val id = module.handleInitializeForOAuth(config())

            val envelope = thrownEnvelope { module.handleStart(id) }

            val recovery = envelope.getJSONObject("recovery")
            val action = recovery.getJSONObject("action")
            assertEquals(HaapiAccessorStore.ERROR_WRONG_KIND, envelope.getString("code"))
            assertEquals(
                "This accessor is OAuth-only. Use an accessor from initializeForHaapi() for flow methods.",
                envelope.getString("errorDescription"),
            )
            assertEquals("unrecoverable", recovery.getString("kind"))
            assertEquals("modifyConfiguration", action.getString("kind"))
            assertEquals("Use an accessor from initializeForHaapi() for flow methods.", action.getString("reason"))
        }

    /**
     * While the first build for an identity is still running, a second initialization with it is refused at
     * once, without a second build.
     */
    @Test
    fun `initializeForHaapi with an identity still being built is refused without building`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } coAnswers {
                gate.await()
                makeMockHaapiAccessor()
            }

            val first =
                async(start = CoroutineStart.UNDISPATCHED) { module.handleInitializeForHaapi(config("account-a")) }
            assertSuspendingBridgeError(
                block = { module.handleInitializeForHaapi(config("account-a")) },
                expectedCode = HaapiAccessorStore.ERROR_ALREADY_INITIALIZED,
            )
            coVerify(exactly = 1) { factoryProvider.createForHaapi(any(), any(), any()) }

            gate.complete(Unit)
            assertNotNull(store.requireHaapi(first.await()))
        }

    /** One identity's failing build frees that identity and leaves the other accessors alone. */
    @Test
    fun `a failed build frees its identity and leaves other accessors open`() =
        runTest {
            val other = openInStore("account-b")
            var firstCall = true
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } coAnswers {
                if (firstCall) {
                    firstCall = false
                    throw IllegalStateException("boom")
                }
                makeMockHaapiAccessor()
            }

            runCatching { module.handleInitializeForHaapi(config("account-a")) }

            assertNotNull(store.requireOAuth(other))
            assertNotNull(store.requireHaapi(module.handleInitializeForHaapi(config("account-a"))))
        }

    // endregion

    // region Closing one of several accessors

    /** A HAAPI entry with [accessor], whose flow offers the submit action. */
    private fun openFlow(
        identity: String,
        accessor: HaapiAccessor = makeMockHaapiAccessor(),
        invoker: HaapiFlowInvoker = countingFlowInvoker(),
        oauthInvoker: OAuthTokenInvoker = mockk(relaxed = true),
    ): String =
        openInStore(
            identity,
            accessor = accessor,
            flowBridge = RNHaapiManagerBridge(invoker, seedingMapping(listOf(submitAction()))),
            oauthBridge = RNOAuthTokenManagerBridge(oauthInvoker),
        )

    @Test
    fun `close of one accessor leaves the other working and closes only the first`() =
        runTest {
            val firstAccessor = makeMockHaapiAccessor()
            val secondInvoker = countingFlowInvoker()
            val secondOAuthInvoker = mockk<OAuthTokenInvoker>(relaxed = true)
            val first = openFlow("account-a", accessor = firstAccessor)
            val second = openFlow("account-b", invoker = secondInvoker, oauthInvoker = secondOAuthInvoker)
            module.handleStart(second)

            module.handleClose(first)

            assertEquals(listOf(firstAccessor), closedAccessors)
            module.handleSubmitForm(second, formRecord(), emptyMap())
            runCatching { module.handleOAuthRefreshAccessToken(second, "rt-b", null) }
            coVerify(exactly = 1) { secondInvoker.submitForm(any(), any()) }
            coVerify(exactly = 1) { secondOAuthInvoker.refreshAccessToken("rt-b", null) }
        }

    @Test
    fun `a closed accessor's id is refused with NOT_INITIALIZED`() =
        runTest {
            val first = openFlow("account-a")
            module.handleClose(first)

            assertSuspendingBridgeError(
                block = { module.handleStart(first) },
                expectedCode = HaapiAccessorStore.ERROR_NOT_INITIALIZED,
            )
        }

    /** A late call carrying a closed accessor's id never reaches the accessor opened afterwards with its identity. */
    @Test
    fun `a stale id after its identity is reopened never reaches the new accessor`() =
        runTest {
            val oldId = openFlow("account-a")
            module.handleClose(oldId)
            val newInvoker = countingFlowInvoker()
            val newId = openFlow("account-a", invoker = newInvoker)

            assertSuspendingBridgeError(
                block = { module.handleStart(oldId) },
                expectedCode = HaapiAccessorStore.ERROR_NOT_INITIALIZED,
            )

            assertNotEquals(oldId, newId)
            coVerify(exactly = 0) { newInvoker.start() }
        }

    @Test
    fun `closing the same accessor twice closes it once`() {
        val accessor = makeMockHaapiAccessor()
        val id = openFlow("account-a", accessor = accessor)

        module.handleClose(id)
        module.handleClose(id)

        assertEquals(listOf(accessor), closedAccessors)
    }

    /** Closing another accessor does not disturb an initialization in flight. */
    @Test
    fun `close of another accessor while a build is in flight lets that init complete`() =
        runTest {
            val other = openFlow("account-b")
            val gate = CompletableDeferred<Unit>()
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } coAnswers {
                gate.await()
                makeMockHaapiAccessor()
            }

            val first =
                async(start = CoroutineStart.UNDISPATCHED) { module.handleInitializeForHaapi(config("account-a")) }
            module.handleClose(other)
            gate.complete(Unit)

            assertNotNull(store.requireHaapi(first.await()))
        }

    @Test
    fun `close-all closes every accessor and frees every identity`() {
        val firstAccessor = makeMockHaapiAccessor()
        val secondAccessor = makeMockHaapiAccessor()
        val ids =
            listOf(
                openFlow("account-a", accessor = firstAccessor),
                openFlow("account-b", accessor = secondAccessor),
                openInStore("account-c", accessor = FakeOAuthAccessor()),
            )

        module.handleCloseAll()

        assertEquals(setOf(firstAccessor, secondAccessor), closedAccessors.toSet())
        ids.forEach { id ->
            val refused = runCatching { store.requireOAuth(id) }.exceptionOrNull() as? HaapiAccessorStore.StoreException
            assertEquals(HaapiAccessorStore.ERROR_NOT_INITIALIZED, refused?.code)
        }
        listOf("account-a", "account-b", "account-c").forEach { store.reserve(it) }
    }

    /**
     * The JS context goes away while a build is in flight: what it built is closed, nothing is stored, and
     * the identity is free for the next context.
     */
    @Test
    fun `close-all while a build is in flight closes what the build made`() =
        runTest {
            val builtHaapiManager = mockk<HaapiManager>(relaxed = true)
            val built =
                mockk<HaapiAccessor>(relaxed = true) {
                    every { haapiManager } returns builtHaapiManager
                    every { oAuthTokenManager } returns mockk<OAuthTokenManager>(relaxed = true)
                }
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } coAnswers {
                module.handleCloseAll()
                built
            }

            assertSuspendingBridgeError(
                block = { module.handleInitializeForHaapi(config()) },
                expectedCode = HaapiAccessorStore.ERROR_NOT_INITIALIZED,
            )

            verify(exactly = 1) { builtHaapiManager.close() }
            store.reserve("account-a")
        }

    // endregion

    // region HSRN-34 — native log valve

    /**
     * Regression for HSRN-34: `OnCreate` installs an [RNLogSink] and sets
     * the level, but the native [HaapiLogger.enabled] valve defaults to
     * `false` in the release driver AAR (it tracks `BuildConfig.DEBUG`).
     * With the valve closed `HaapiLogger.shouldLog(...)` is `false` for
     * every level, so the just-installed sink never fires and JS sees no
     * native SDK logs. `installNativeLogBridge` must open it.
     */
    @Test
    fun `installNativeLogBridge opens the native HaapiLogger valve`() {
        // Simulate the release-AAR default where the valve is closed.
        HaapiLogger.enabled = false

        module.installNativeLogBridge()

        assertTrue(
            "HaapiLogger must be enabled so the installed RNLogSink receives native SDK logs.",
            HaapiLogger.enabled,
        )
        assertTrue(
            "Sensitive values must be masked by default.",
            HaapiLogger.isSensitiveValueMasked,
        )
    }

    /**
     * `configureLogger` is the host's only logging-control entry point and
     * `RNLogLevel` has no "off" value, so it must keep the native valve open
     * (not just forward the level/masking). Were the shared global
     * [HaapiLogger.enabled] ever flipped off, this is the call a host would
     * use to recover — it must not silently no-op. (HSRN-34)
     */
    @Test
    fun `configureLogger keeps the native HaapiLogger valve open and forwards masking`() {
        // Valve closed, masking on — opposite of what the config below requests.
        HaapiLogger.enabled = false
        val configuration =
            RNLoggerConfigurationRecord().apply {
                logLevel = RNLogLevel.DEBUG
                isSensitiveValueMasked = false
            }

        module.handleConfigureLogger(configuration)

        assertTrue(
            "configureLogger must keep the native valve open so the chosen level takes effect.",
            HaapiLogger.enabled,
        )
        assertEquals(
            "configureLogger must forward the requested masking flag.",
            false,
            HaapiLogger.isSensitiveValueMasked,
        )
    }

    // endregion

    // region Lifecycle — round trips

    @Test
    fun `initializeForHaapi then close then initializeForHaapi gives a new id`() =
        runTest {
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returnsMany
                listOf(makeMockHaapiAccessor(), makeMockHaapiAccessor())

            val firstId = module.handleInitializeForHaapi(config())
            module.handleClose(firstId)
            val secondId = module.handleInitializeForHaapi(config())

            assertNotEquals("a reopened identity gets a new id", firstId, secondId)
            assertNotNull(store.requireHaapi(secondId))
            assertSuspendingBridgeError(
                block = { module.handleStart(firstId) },
                expectedCode = HaapiAccessorStore.ERROR_NOT_INITIALIZED,
            )
        }

    @Test
    fun `initializeForOAuth then close then initializeForOAuth gives a new id`() =
        runTest {
            every { factoryProvider.createForOAuth(any(), any()) } returnsMany
                listOf(makeMockOAuthAccessor(), makeMockOAuthAccessor())

            val firstId = module.handleInitializeForOAuth(config())
            module.handleClose(firstId)
            val secondId = module.handleInitializeForOAuth(config())

            assertNotEquals(firstId, secondId)
            assertNotNull(store.requireOAuth(secondId))
        }

    // endregion

    // region App resolvers the SDK ignores are reported

    private val clockConflict =
        "NativeRegistry: ${ConflictingClockResolver::class.java.name} answers 'default' for " +
            "androidConfig.currentTimeMillisProviderOption, a value the SDK always supplies itself; the SDK uses its " +
            "own. To use your resolver, have it answer 'custom' and select Custom for " +
            "androidConfig.currentTimeMillisProviderOption."

    private fun isRegistryWarning(message: String) = message.startsWith("NativeRegistry:")

    @Test
    fun `initializeForHaapi reports an app resolver answering a value the SDK owns`() =
        runTest {
            NativeRegistry.shared.replaceResolver(CurrentTimeMillisProvider::class.java, conflictingClock)
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns makeMockHaapiAccessor()

            module.handleInitializeForHaapi(RNHaapiConfigurationRecord())

            verify(exactly = 1) { module.log.warning(clockConflict, any()) }
        }

    @Test
    fun `initializeForOAuth reports an app resolver answering a value the SDK owns`() =
        runTest {
            NativeRegistry.shared.replaceResolver(CurrentTimeMillisProvider::class.java, conflictingClock)
            every { factoryProvider.createForOAuth(any(), any()) } returns makeMockOAuthAccessor()

            module.handleInitializeForOAuth(RNHaapiConfigurationRecord())

            verify(exactly = 1) { module.log.warning(clockConflict, any()) }
        }

    @Test
    fun `the report is repeated at every initialization`() =
        runTest {
            NativeRegistry.shared.replaceResolver(CurrentTimeMillisProvider::class.java, conflictingClock)
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returnsMany
                listOf(makeMockHaapiAccessor(), makeMockHaapiAccessor())

            module.handleClose(module.handleInitializeForHaapi(RNHaapiConfigurationRecord()))
            module.handleInitializeForHaapi(RNHaapiConfigurationRecord())

            verify(exactly = 2) { module.log.warning(clockConflict, any()) }
        }

    @Test
    fun `a correctly configured app gets no report`() =
        runTest {
            NativeRegistry.shared.replaceResolver(CurrentTimeMillisProvider::class.java, customOnly)
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns makeMockHaapiAccessor()

            module.handleInitializeForHaapi(RNHaapiConfigurationRecord())

            verify(exactly = 0) { module.log.warning(match { isRegistryWarning(it) }, any()) }
        }

    // A resolver the SDK doesn't use never fails initialization; its failure is reported by type only.
    @Test
    fun `an app resolver that throws is reported and initialization still succeeds`() =
        runTest {
            NativeRegistry.shared.replaceResolver(Any::class.java, throwingResolver)
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns makeMockHaapiAccessor()

            val id = module.handleInitializeForHaapi(RNHaapiConfigurationRecord())

            assertNotNull(store.requireHaapi(id))
            verify(exactly = 1) {
                module.log.warning(
                    "NativeRegistry: ${ThrowingAppResolver::class.java.name} threw java.lang.IllegalStateException " +
                        "when asked for 'default' (androidConfig.currentTimeMillisProviderOption); the SDK uses its " +
                        "own and continues. A resolver should return null for keys it doesn't serve.",
                    any(),
                )
            }
            verify(exactly = 0) { module.log.warning(match { it.contains("s3cr3t-failure") }, any()) }
        }

    // A failure the check can't report against one resolver skips the check, never the initialization.
    @Test
    fun `a check that fails is reported as skipped and initialization still succeeds`() =
        runTest {
            NativeRegistry.shared.replaceResolver(CurrentTimeMillisProvider::class.java, unfinished)
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns makeMockHaapiAccessor()

            val id = module.handleInitializeForHaapi(RNHaapiConfigurationRecord())

            assertNotNull(store.requireHaapi(id))
            verify(exactly = 1) {
                module.log.warning(
                    "NativeRegistry: the check for ignored resolvers was skipped (NotImplementedError).",
                    any(),
                )
            }
        }

    // A rejected re-initialization does no work, the report included.
    @Test
    fun `a rejected re-initialization reports nothing`() =
        runTest {
            NativeRegistry.shared.replaceResolver(CurrentTimeMillisProvider::class.java, conflictingClock)
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns makeMockHaapiAccessor()
            module.handleInitializeForHaapi(RNHaapiConfigurationRecord())

            assertSuspendingBridgeError(
                block = { module.handleInitializeForHaapi(RNHaapiConfigurationRecord()) },
                expectedCode = HaapiAccessorStore.ERROR_ALREADY_INITIALIZED,
            )

            verify(exactly = 1) { module.log.warning(clockConflict, any()) }
        }

    // endregion

    // region Legacy plaintext key material when token binding is off

    private fun unboundConfig() = RNHaapiConfigurationRecord()

    private fun boundConfig() =
        RNHaapiConfigurationRecord().apply {
            androidConfig.tokenBindingConfiguration =
                AndroidTokenBindingConfigurationRecord().apply { kind = TokenBindingKind.BOUND }
        }

    /** A complete bound configuration that keeps its tokens in the app's own storage. */
    private fun customStorageConfig() =
        RNHaapiConfigurationRecord().apply {
            baseUrl = "https://idsvr.example"
            tokenEndpointUrl = "https://idsvr.example/token"
            authorizationEndpointUrl = "https://idsvr.example/authorize"
            androidConfig.clientId = "client"
            androidConfig.appRedirect = "app://callback"
            androidConfig.tokenBindingConfiguration =
                AndroidTokenBindingConfigurationRecord().apply {
                    kind = TokenBindingKind.BOUND
                    keyType = RNDpopKeyPolicy.AUTO
                    keyPairAlgorithmConfiguration = KeyPairAlgorithmConfigurationRecord()
                    storageOption = StorageOption.CUSTOM
                }
        }

    private fun recordMigrations(): MutableList<StorageResolver> {
        val resolvers = mutableListOf<StorageResolver>()
        module.migrateLegacyStorage = { _, resolver -> resolvers += resolver }
        return resolvers
    }

    @Test
    fun `unbound initializeForHaapi runs the legacy storage migration`() =
        runTest {
            val migrations = recordMigrations()
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns makeMockHaapiAccessor()

            module.handleInitializeForHaapi(unboundConfig())

            assertEquals(1, migrations.size)
        }

    // With no accessor left open, each initialization opens the default storage afresh, so an unfinished move of
    // earlier versions' values is retried and the bounded storage-unavailable failure keeps counting across
    // retries. The registry holds only the latest one, so the default storage looked up during an
    // initialization is the one it opened.
    @Test
    fun `each initialization after the last close gets a fresh default storage and the registry holds the latest`() =
        runTest {
            val migrations = recordMigrations()
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } answers { makeMockHaapiAccessor() }

            repeat(9) { module.handleClose(module.handleInitializeForHaapi(unboundConfig())) }
            module.handleInitializeForHaapi(unboundConfig())

            assertEquals(10, migrations.size)
            assertEquals(10, migrations.toSet().size)
            // Handing the registry the latest storage again returns the one it held: the latest itself.
            assertSame(
                migrations.last(),
                NativeRegistry.shared.provideSdkResolver(RNStorage::class.java, migrations.last()),
            )
        }

    // Custom is how an app uses its own storage. Its resolver also answering the default value changes
    // nothing and isn't reported: the configuration doesn't use the default.
    @Test
    fun `custom storage is the app's own even when its resolver also answers the default`() =
        runTest {
            NativeRegistry.shared.replaceResolver(RNStorage::class.java, appStorage)
            var binding: DpopTokenBindingConfiguration? = null
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } answers {
                binding = firstArg<RNHaapiConfigurationRecord>().toHaapiConfiguration(secondArg()).dpopTokenBinding
                makeMockHaapiAccessor()
            }

            module.handleInitializeForHaapi(customStorageConfig())

            binding!!.storage.set("value", "entry")
            assertEquals("value", appStorage.values["entry"])
            verify(exactly = 0) { module.log.warning(match { isRegistryWarning(it) }, any()) }
        }

    @Test
    fun `unbound initializeForOAuth migrates legacy storage`() =
        runTest {
            val migrations = recordMigrations()
            every { factoryProvider.createForOAuth(any(), any()) } returns makeMockOAuthAccessor()

            module.handleInitializeForOAuth(unboundConfig())

            assertEquals(1, migrations.size)
        }

    // Bound configurations open the storage through the conversion, as before; no separate migration.
    @Test
    fun `bound initialization does not run the separate migration`() =
        runTest {
            val migrations = recordMigrations()
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns makeMockHaapiAccessor()

            module.handleInitializeForHaapi(boundConfig())

            assertEquals(0, migrations.size)
        }

    // A deprecated setting in a configuration built without the factories is bound, so it is not
    // treated as "no binding" by the migration either.
    @Suppress("DEPRECATION")
    @Test
    fun `a deprecated bound setting does not run the separate migration`() =
        runTest {
            val migrations = recordMigrations()
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns makeMockHaapiAccessor()
            val config =
                RNHaapiConfigurationRecord().apply {
                    androidConfig.tokenBoundConfiguration = AndroidTokenBoundConfigurationRecord()
                }

            module.handleInitializeForHaapi(config)

            assertEquals(0, migrations.size)
        }

    @Test
    fun `a failing migration never fails initialization`() =
        runTest {
            module.migrateLegacyStorage = { _, _ -> throw IllegalStateException("Keystore unavailable") }
            val accessor = makeMockHaapiAccessor()
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns accessor

            val id = module.handleInitializeForHaapi(unboundConfig())

            assertNotNull(store.requireHaapi(id))
        }

    // The factory validates the binding before the migration runs; should the migration ever be the
    // first to reject it, initialization still succeeds and only the migration is skipped.
    @Suppress("DEPRECATION")
    @Test
    fun `a binding the migration rejects never fails initialization`() =
        runTest {
            val migrations = recordMigrations()
            val accessor = makeMockHaapiAccessor()
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns accessor
            val config =
                boundConfig().apply {
                    androidConfig.tokenBoundConfiguration = AndroidTokenBoundConfigurationRecord()
                }

            val id = module.handleInitializeForHaapi(config)

            assertNotNull(store.requireHaapi(id))
            assertEquals(0, migrations.size)
        }

    // An app may register its own storage for the default option; the migration must only ever touch
    // the SDK's own default storage, even when the app's resolver is first in the registry.
    @Test
    fun `the migration never calls app-registered storage`() {
        val appStorageLookups = mutableListOf<String>()
        NativeRegistry.shared.addResolver(
            RNStorage::class.java,
            object : Resolver<RNStorage> {
                override fun resolve(key: String): RNStorage? {
                    if (key == StorageOption.DEFAULT.value) appStorageLookups += key
                    return null
                }
            },
        )
        val legacy = InMemorySharedPreferences()
        legacy.edit().putString(softwareKeyName("haapi_token_bound_key"), storedSoftwareKeyPair()).commit()
        every { mockContext.getSharedPreferences("haapi_token_bound_storage", any()) } returns legacy
        var ownStorageOpens = 0
        val ownResolver =
            StorageResolver(warn = {}) {
                ownStorageOpens++
                mockk(relaxed = true)
            }

        module.migrateLegacyStorage(mockContext, ownResolver)

        assertEquals(1, ownStorageOpens)
        assertEquals(emptyList<String>(), appStorageLookups)
    }

    // endregion

    // region One default storage for every live accessor

    // Each unbound init hands the migration the SDK's default storage resolver, which is how these
    // observe which resolver an init registered.

    @Test
    fun `a second accessor shares the default storage of the first`() =
        runTest {
            val migrations = recordMigrations()
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returnsMany
                listOf(makeMockHaapiAccessor(), makeMockHaapiAccessor())

            module.handleInitializeForHaapi(config("account-a"))
            module.handleInitializeForHaapi(config("account-b"))

            assertEquals(2, migrations.size)
            assertSame("live accessors share one opened default storage", migrations[0], migrations[1])
        }

    @Test
    fun `an accessor still being built shares its default storage with the next one`() =
        runTest {
            val migrations = recordMigrations()
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } coAnswers {
                if (++calls == 1) gate.await()
                makeMockHaapiAccessor()
            }

            val first =
                async(start = CoroutineStart.UNDISPATCHED) { module.handleInitializeForHaapi(config("account-a")) }
            // B registers its resolvers now, while A still builds; its own build waits for A's.
            val second =
                async(start = CoroutineStart.UNDISPATCHED) { module.handleInitializeForHaapi(config("account-b")) }
            gate.complete(Unit)
            first.await()
            second.await()

            assertEquals(2, migrations.size)
            assertSame(migrations[0], migrations[1])
        }

    /**
     * The shared storage may have fallen back to the plaintext store when it opened; each init that joins
     * the live accessors gives the encrypted store another try, as a fresh open used to.
     */
    @Test
    fun `an init joining the live accessors retries their default storage`() =
        runTest {
            var opens = 0
            module.newDefaultStorageResolver = {
                StorageResolver(warn = {}) {
                    opens++
                    mockk(relaxed = true)
                }
            }
            val migrations = recordMigrations()
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returnsMany
                listOf(makeMockHaapiAccessor(), makeMockHaapiAccessor())
            module.handleInitializeForHaapi(config("account-a"))
            // The first accessor's native SDK opens the default storage.
            migrations[0].resolve(StorageOption.DEFAULT.value)

            module.handleInitializeForHaapi(config("account-b"))

            assertEquals(2, opens)
        }

    /** With no accessor open, an init opens the default storage afresh, as it always has. */
    @Test
    fun `an init with no accessor open gets a fresh default storage`() =
        runTest {
            val migrations = recordMigrations()
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returnsMany
                listOf(makeMockHaapiAccessor(), makeMockHaapiAccessor(), makeMockHaapiAccessor())

            module.handleClose(module.handleInitializeForHaapi(config("account-a")))
            val second = module.handleInitializeForHaapi(config("account-a"))
            module.handleCloseAll()
            module.handleInitializeForHaapi(config("account-b"))

            assertEquals(3, migrations.size)
            assertNotSame("after the last close", migrations[0], migrations[1])
            assertNotSame("after a teardown", migrations[1], migrations[2])
            assertNotNull(second)
        }

    @Test
    fun `a failed build while another accessor is open keeps the shared default storage`() =
        runTest {
            val migrations = recordMigrations()
            var calls = 0
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } coAnswers {
                if (++calls == 2) throw IllegalStateException("boom")
                makeMockHaapiAccessor()
            }

            module.handleInitializeForHaapi(config("account-a"))
            runCatching { module.handleInitializeForHaapi(config("account-b")) }
            module.handleInitializeForHaapi(config("account-c"))

            assertEquals(2, migrations.size)
            assertSame(migrations[0], migrations[1])
        }

    /**
     * `close` is a synchronous call on the JS thread, so it must not wait for a joining init's storage
     * retry, which may open the Keystore.
     */
    @Test
    fun `closing an accessor does not wait for a joining init's storage retry`() {
        val retrying = CountDownLatch(1)
        val release = CountDownLatch(1)
        var resolver: StorageResolver? = null
        module.newDefaultStorageResolver = {
            StorageResolver(warn = {}) { mayFail ->
                if (!mayFail) {
                    retrying.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                mockk<RNStorage>(relaxed = true)
            }.also { resolver = it }
        }
        module.migrateLegacyStorage = { _, _ -> }
        coEvery { factoryProvider.createForHaapi(any(), any(), any()) } answers { makeMockHaapiAccessor() }
        val first = runBlocking { module.handleInitializeForHaapi(config("account-a")) }
        // The first accessor's native SDK opens the default storage.
        resolver!!.resolve(StorageOption.DEFAULT.value)
        val joining = thread { runBlocking { module.handleInitializeForHaapi(config("account-b")) } }
        val closer = Executors.newSingleThreadExecutor()
        try {
            assertTrue("the joining init is retrying", retrying.await(5, TimeUnit.SECONDS))

            closer.submit { module.handleClose(first) }.get(2, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            joining.join()
            closer.shutdown()
        }
    }

    @Test
    fun `an init that fails to wire its bridges with nothing else open lets the default storage go`() =
        runTest {
            val migrations = recordMigrations()
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returnsMany
                listOf(haapiAccessorFailingToWire(), makeMockHaapiAccessor())

            runCatching { module.handleInitializeForHaapi(config("account-a")) }
            module.handleInitializeForHaapi(config("account-b"))

            assertEquals(2, migrations.size)
            assertNotSame(migrations[0], migrations[1])
        }

    // endregion

    // region Hardware-only DPoP key failures report the DPoP code, as on iOS

    /**
     * An accessor whose flow fails the way the native SDK does when the device can't create a hardware
     * key, running with the given effective attestation and key policy.
     */
    private fun accessorFailingOnTheKeystore(
        useAttestation: Boolean,
        keyType: DpopKeyPolicy?,
    ): HaapiAccessor {
        val effective =
            mockk<HaapiConfigurable> {
                every { this@mockk.useAttestation } returns useAttestation
                every { dpopTokenBinding } returns
                    keyType?.let { policy ->
                        mockk<DpopTokenBindingConfiguration> {
                            every { this@mockk.keyType } returns
                                policy
                        }
                    }
            }
        val manager =
            mockk<HaapiManager>(relaxed = true) {
                every { haapiConfiguration } returns effective
                coEvery { start(any()) } throws HaapiUnrecoverableException.KeyStoreException(Exception("keystore"))
            }
        return mockk<HaapiAccessor>(relaxed = true) {
            every { haapiManager } returns manager
            every { oAuthTokenManager } returns mockk<OAuthTokenManager>(relaxed = true)
        }
    }

    @Test
    fun `a hardware-only key the device cannot create reports the DPoP key creation code`() =
        runTest {
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns
                accessorFailingOnTheKeystore(useAttestation = false, keyType = DpopKeyPolicy.Hardware)
            val id = module.handleInitializeForHaapi(RNHaapiConfigurationRecord())

            assertSuspendingBridgeError(
                block = { module.handleStart(id) },
                expectedCode = "HAAPI_DPOP_KEY_CREATION_FAILURE",
                expectedCategory = "dpop",
            )
        }

    // The configuration asked for attestation, but the native SDK fell back to registration without it
    // (a stored DCR client, or attestation unsupported): the key policy applied, so the failure is DPoP's.
    @Test
    fun `the effective configuration decides after a fallback to registration without attestation`() =
        runTest {
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns
                accessorFailingOnTheKeystore(useAttestation = false, keyType = DpopKeyPolicy.Hardware)
            val configured =
                RNHaapiConfigurationRecord().apply { androidConfig.attestationConfiguration.useAttestation = true }
            val id = module.handleInitializeForHaapi(configured)

            assertSuspendingBridgeError(
                block = { module.handleStart(id) },
                expectedCode = "HAAPI_DPOP_KEY_CREATION_FAILURE",
                expectedCategory = "dpop",
            )
        }

    @Test
    fun `a keystore failure with attestation in effect stays an attestation failure`() =
        runTest {
            coEvery { factoryProvider.createForHaapi(any(), any(), any()) } returns
                accessorFailingOnTheKeystore(useAttestation = true, keyType = DpopKeyPolicy.Hardware)
            val id = module.handleInitializeForHaapi(RNHaapiConfigurationRecord())

            assertSuspendingBridgeError(
                block = { module.handleStart(id) },
                expectedCode = "HAAPI_ATTESTATION_FAILURE",
                expectedCategory = "attestation",
            )
        }

    // endregion
}

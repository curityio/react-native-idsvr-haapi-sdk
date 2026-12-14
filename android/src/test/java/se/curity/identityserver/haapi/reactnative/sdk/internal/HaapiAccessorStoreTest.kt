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
package se.curity.identityserver.haapi.reactnative.sdk.internal

import android.os.Parcel
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import se.curity.identityserver.haapi.android.sdk.HaapiAccessor
import se.curity.identityserver.haapi.android.sdk.HaapiManager
import se.curity.identityserver.haapi.android.sdk.OAuthAccessor
import se.curity.identityserver.haapi.android.sdk.OAuthTokenManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// region Fakes
//
// HaapiAccessor / OAuthAccessor are interfaces in the native SDK. The underlying
// HaapiManager and OAuthTokenManager have `internal` constructors, and the store
// never reads them (closing runs through the injected `closeHaapi`), so throwing
// when those getters are touched is the right failure mode.

private class FakeHaapiAccessor : HaapiAccessor {
    override val haapiManager: HaapiManager
        get() = throw UnsupportedOperationException(
            "FakeHaapiAccessor.haapiManager is not available in JVM unit tests.",
        )
    override val oAuthTokenManager: OAuthTokenManager
        get() = throw UnsupportedOperationException(
            "FakeHaapiAccessor.oAuthTokenManager is not available in JVM unit tests.",
        )

    override fun describeContents(): Int = 0

    override fun writeToParcel(
        dest: Parcel,
        flags: Int,
    ) = throw UnsupportedOperationException(
        "FakeHaapiAccessor is not intended to be parcelized.",
    )
}

private class FakeOAuthAccessor : OAuthAccessor {
    override val oAuthTokenManager: OAuthTokenManager
        get() = throw UnsupportedOperationException(
            "FakeOAuthAccessor.oAuthTokenManager is not available in JVM unit tests.",
        )

    override fun describeContents(): Int = 0

    override fun writeToParcel(
        dest: Parcel,
        flags: Int,
    ) = throw UnsupportedOperationException(
        "FakeOAuthAccessor is not intended to be parcelized.",
    )
}

// The store only keeps and returns the bridges built from an accessor; their
// invokers are never called here.
private fun haapiEntry(accessor: HaapiAccessor = FakeHaapiAccessor()) =
    HaapiAccessorStore.Entry(
        accessor = accessor,
        flowBridge = RNHaapiManagerBridge(invoker = mockk(relaxed = true)),
        oauthBridge = RNOAuthTokenManagerBridge(invoker = mockk(relaxed = true)),
    )

private fun oauthEntry() =
    HaapiAccessorStore.Entry(
        accessor = FakeOAuthAccessor(),
        flowBridge = null,
        oauthBridge = RNOAuthTokenManagerBridge(invoker = mockk(relaxed = true)),
    )

// endregion

class HaapiAccessorStoreTest {
    /** Reserves [identity] and commits [entry] under it, returning the accessor id. */
    private fun HaapiAccessorStore.open(
        identity: String,
        entry: HaapiAccessorStore.Entry,
    ): String = reserve(identity).also { commit(it, entry) }

    private fun assertStoreError(
        code: String,
        body: () -> Unit,
    ) {
        val ex = assertThrows(HaapiAccessorStore.StoreException::class.java) { body() }
        assertEquals(code, ex.code)
    }

    // region Distinct identities

    @Test
    fun reserveIssuesADistinctIdPerIdentity() {
        val store = HaapiAccessorStore(closeHaapi = {})

        val ids = listOf("account-a", "account-b", "account-c").map { store.reserve(it) }

        assertEquals(3, ids.toSet().size)
    }

    @Test
    fun committedAccessorsWithDistinctIdentitiesEachResolveTheirOwnBridges() {
        val store = HaapiAccessorStore(closeHaapi = {})
        val first = haapiEntry()
        val second = haapiEntry()
        val third = oauthEntry()

        val firstId = store.open("account-a", first)
        val secondId = store.open("account-b", second)
        val thirdId = store.open("account-c", third)

        assertSame(first.flowBridge, store.requireHaapi(firstId))
        assertSame(second.flowBridge, store.requireHaapi(secondId))
        assertSame(first.oauthBridge, store.requireOAuth(firstId))
        assertSame(second.oauthBridge, store.requireOAuth(secondId))
        assertSame(third.oauthBridge, store.requireOAuth(thirdId))
    }

    @Test
    fun requireHaapiForAnOAuthOnlyAccessorThrowsWrongKind() {
        val store = HaapiAccessorStore(closeHaapi = {})
        val id = store.open("account-a", oauthEntry())

        assertStoreError(HaapiAccessorStore.ERROR_WRONG_KIND) { store.requireHaapi(id) }
    }

    // endregion

    // region Same identity is refused (HSRN-42 order: the claim precedes any build)

    @Test
    fun reserveRefusesAnIdentityHeldByAnOpenHaapiAccessor() {
        val store = HaapiAccessorStore(closeHaapi = {})
        store.open("account-a", haapiEntry())

        assertStoreError(HaapiAccessorStore.ERROR_ALREADY_INITIALIZED) { store.reserve("account-a") }
    }

    @Test
    fun reserveRefusesAnIdentityHeldByAnOpenOAuthAccessor() {
        val store = HaapiAccessorStore(closeHaapi = {})
        store.open("account-a", oauthEntry())

        assertStoreError(HaapiAccessorStore.ERROR_ALREADY_INITIALIZED) { store.reserve("account-a") }
    }

    /**
     * The claim is what keeps a second build for the same identity from reaching
     * the native SDK's own duplicate detection.
     */
    @Test
    fun reserveRefusesAnIdentityStillBeingBuilt() {
        val store = HaapiAccessorStore(closeHaapi = {})
        store.reserve("account-a")

        assertStoreError(HaapiAccessorStore.ERROR_ALREADY_INITIALIZED) { store.reserve("account-a") }
    }

    @Test
    fun identitiesAreComparedExactly() {
        val store = HaapiAccessorStore(closeHaapi = {})
        store.open("account-a", haapiEntry())

        store.reserve("Account-A")
        store.reserve("account-a ")
    }

    @Test
    fun racingReservesForOneIdentityLetExactlyOneWin() {
        val store = HaapiAccessorStore(closeHaapi = {})
        val won = AtomicInteger()
        val refused = AtomicInteger()
        val executor = Executors.newFixedThreadPool(8)
        val latch = CountDownLatch(50)

        repeat(50) {
            executor.submit {
                try {
                    store.reserve("account-a")
                    won.incrementAndGet()
                } catch (e: HaapiAccessorStore.StoreException) {
                    if (e.code == HaapiAccessorStore.ERROR_ALREADY_INITIALIZED) refused.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }
        }
        val finished = latch.await(5, TimeUnit.SECONDS)
        executor.shutdownNow()
        assertTrue("every task finished: a deadlock fails the test instead of hanging it", finished)

        assertEquals(1, won.get())
        assertEquals(49, refused.get())
    }

    // endregion

    // region Reservations

    /** A reservation is a claim on the identity, not an accessor. */
    @Test
    fun aReservedIdIsNotYetUsable() {
        val store = HaapiAccessorStore(closeHaapi = {})
        val id = store.reserve("account-a")

        assertStoreError(HaapiAccessorStore.ERROR_NOT_INITIALIZED) { store.requireHaapi(id) }
        assertStoreError(HaapiAccessorStore.ERROR_NOT_INITIALIZED) { store.requireOAuth(id) }
    }

    /** A failed build hands its identity back — and only that reservation is released. */
    @Test
    fun cancelReservationFreesOnlyThatIdentity() {
        val store = HaapiAccessorStore(closeHaapi = {})
        val first = store.reserve("account-a")
        store.reserve("account-b")

        store.cancelReservation(first)

        store.reserve("account-a")
        assertStoreError(HaapiAccessorStore.ERROR_ALREADY_INITIALIZED) { store.reserve("account-b") }
    }

    /** A stale build cancelling late must not release an open accessor. */
    @Test
    fun cancelReservationOfAnOpenAccessorDoesNothing() {
        val store = HaapiAccessorStore(closeHaapi = {})
        val entry = haapiEntry()
        val id = store.open("account-a", entry)

        store.cancelReservation(id)

        assertSame(entry.flowBridge, store.requireHaapi(id))
    }

    /**
     * A stale build cancelling late, after a teardown dropped its claim, must not
     * release a newer claim on the same identity.
     */
    @Test
    fun aStaleCancelReservationLeavesANewerClaimOnItsIdentity() {
        val store = HaapiAccessorStore(closeHaapi = {})
        val stale = store.reserve("account-a")
        store.clear()
        store.reserve("account-a")

        store.cancelReservation(stale)

        assertStoreError(HaapiAccessorStore.ERROR_ALREADY_INITIALIZED) { store.reserve("account-a") }
    }

    @Test
    fun commitForAnUnknownIdThrowsNotInitialized() {
        val store = HaapiAccessorStore(closeHaapi = {})

        assertStoreError(HaapiAccessorStore.ERROR_NOT_INITIALIZED) { store.commit("never-issued", haapiEntry()) }
    }

    // endregion

    // region Unknown and closed ids

    @Test
    fun requireForAnUnknownIdThrowsNotInitialized() {
        val store = HaapiAccessorStore(closeHaapi = {})

        assertStoreError(HaapiAccessorStore.ERROR_NOT_INITIALIZED) { store.requireHaapi("never-issued") }
        assertStoreError(HaapiAccessorStore.ERROR_NOT_INITIALIZED) { store.requireOAuth("never-issued") }
    }

    // endregion

    // region close(id)

    @Test
    fun closeRemovesOnlyThatAccessorAndClosesItsNativeAccessor() {
        val closed = mutableListOf<HaapiAccessor>()
        val store = HaapiAccessorStore(closeHaapi = { closed += it })
        val firstAccessor = FakeHaapiAccessor()
        val first = haapiEntry(firstAccessor)
        val second = haapiEntry()
        val firstId = store.open("account-a", first)
        val secondId = store.open("account-b", second)

        val tornDown = store.close(firstId)

        assertSame("close returns the flow bridge so its cache can be cleared", first.flowBridge, tornDown)
        assertEquals(listOf<HaapiAccessor>(firstAccessor), closed)
        assertStoreError(HaapiAccessorStore.ERROR_NOT_INITIALIZED) { store.requireHaapi(firstId) }
        assertSame(second.flowBridge, store.requireHaapi(secondId))
    }

    @Test
    fun closeFreesTheIdentityAndANewAccessorGetsANewId() {
        val store = HaapiAccessorStore(closeHaapi = {})
        val oldId = store.open("account-a", haapiEntry())
        store.close(oldId)

        val newEntry = haapiEntry()
        val newId = store.open("account-a", newEntry)

        assertNotEquals(oldId, newId)
        assertStoreError(HaapiAccessorStore.ERROR_NOT_INITIALIZED) { store.requireHaapi(oldId) }
        assertSame(newEntry.flowBridge, store.requireHaapi(newId))
    }

    @Test
    fun closingTwiceOrAnUnknownIdIsANoOp() {
        val closes = AtomicInteger()
        val store = HaapiAccessorStore(closeHaapi = { closes.incrementAndGet() })
        val id = store.open("account-a", haapiEntry())

        store.close(id)
        assertNull(store.close(id))
        assertNull(store.close("never-issued"))

        assertEquals(1, closes.get())
    }

    @Test
    fun closingAnOAuthOnlyAccessorClosesNothingAndReturnsNoFlowBridge() {
        val closes = AtomicInteger()
        val store = HaapiAccessorStore(closeHaapi = { closes.incrementAndGet() })
        val id = store.open("account-a", oauthEntry())

        assertNull(store.close(id))

        assertEquals(0, closes.get())
        assertStoreError(HaapiAccessorStore.ERROR_NOT_INITIALIZED) { store.requireOAuth(id) }
    }

    /**
     * `close(id)` ends that accessor even while it is still being built: the build's
     * commit then fails, and the module closes what it built.
     */
    @Test
    fun closingAReservedIdMakesItsCommitFail() {
        val store = HaapiAccessorStore(closeHaapi = {})
        val id = store.reserve("account-a")

        store.close(id)

        assertStoreError(HaapiAccessorStore.ERROR_NOT_INITIALIZED) { store.commit(id, haapiEntry()) }
    }

    // endregion

    // region clear()

    @Test
    fun clearClosesEveryHaapiAccessorAndReturnsEveryFlowBridge() {
        val closed = mutableListOf<HaapiAccessor>()
        val store = HaapiAccessorStore(closeHaapi = { closed += it })
        val firstAccessor = FakeHaapiAccessor()
        val secondAccessor = FakeHaapiAccessor()
        val first = haapiEntry(firstAccessor)
        val second = haapiEntry(secondAccessor)
        val ids =
            listOf(
                store.open("account-a", first),
                store.open("account-b", second),
                store.open("account-c", oauthEntry()),
            )

        val tornDown = store.clear()

        assertEquals(setOf(first.flowBridge, second.flowBridge), tornDown.toSet())
        assertEquals(setOf<HaapiAccessor>(firstAccessor, secondAccessor), closed.toSet())
        ids.forEach { id -> assertStoreError(HaapiAccessorStore.ERROR_NOT_INITIALIZED) { store.requireOAuth(id) } }
    }

    /**
     * The JS context is gone after `clear()`, so a build still in flight must not
     * store its accessor: nothing could ever close it.
     */
    @Test
    fun clearDropsPendingReservationsSoTheirCommitFails() {
        val store = HaapiAccessorStore(closeHaapi = {})
        val id = store.reserve("account-a")

        store.clear()

        assertStoreError(HaapiAccessorStore.ERROR_NOT_INITIALIZED) { store.commit(id, haapiEntry()) }
        store.reserve("account-a")
    }

    /** An init waiting to build checks its claim first: after `clear()` it must not build at all. */
    @Test
    fun clearDropsPendingReservationsSoRequireReservedFails() {
        val store = HaapiAccessorStore(closeHaapi = {})
        val id = store.reserve("account-a")
        store.requireReserved(id)

        store.clear()

        assertStoreError(HaapiAccessorStore.ERROR_NOT_INITIALIZED) { store.requireReserved(id) }
    }

    @Test
    fun clearOnAnEmptyStoreIsANoOp() {
        assertTrue(HaapiAccessorStore(closeHaapi = {}).clear().isEmpty())
    }

    // endregion

    // region isEmpty

    @Test
    fun isEmptyOnlyWhenNoAccessorIsOpenOrBeingBuilt() {
        val store = HaapiAccessorStore(closeHaapi = {})
        assertTrue(store.isEmpty)

        val reserved = store.reserve("account-a")
        assertFalse("a build in flight counts", store.isEmpty)

        store.commit(reserved, haapiEntry())
        assertFalse(store.isEmpty)

        store.close(reserved)
        assertTrue(store.isEmpty)
    }

    // endregion

    // region Lock-release ordering

    /**
     * The native close runs after the store's monitor is released and after the
     * accessor is gone. The callback reaches the store from another thread, which
     * would block on a held monitor (JVM monitors are reentrant, so a call on the
     * closing thread would prove nothing), and sees the accessor closed.
     */
    @Test
    fun closeAndClearRunNativeCloseOutsideTheMonitor() {
        val otherThread = Executors.newSingleThreadExecutor()
        try {
            for (teardown in listOf("close", "clear")) {
                var observed: String? = null
                var id = ""
                lateinit var store: HaapiAccessorStore
                store =
                    HaapiAccessorStore(
                        closeHaapi = { _ ->
                            observed =
                                otherThread
                                    .submit<String?> {
                                        try {
                                            store.requireOAuth(id)
                                            null
                                        } catch (e: HaapiAccessorStore.StoreException) {
                                            e.code
                                        }
                                    }.get(5, TimeUnit.SECONDS)
                        },
                    )
                id = store.open("account-a", haapiEntry())

                if (teardown == "close") store.close(id) else store.clear()

                assertEquals(teardown, HaapiAccessorStore.ERROR_NOT_INITIALIZED, observed)
            }
        } finally {
            otherThread.shutdownNow()
        }
    }

    // endregion

    // region Concurrency smoke test

    @Test
    fun concurrentOpensAndClosesLeaveAConsistentStore() {
        val store = HaapiAccessorStore(closeHaapi = {})
        val iterations = 1000
        val executor = Executors.newFixedThreadPool(8)
        val latch = CountDownLatch(iterations)

        repeat(iterations) { i ->
            executor.submit {
                try {
                    if (i % 3 == 0) {
                        store.clear()
                    } else {
                        try {
                            val id = store.reserve("account-${i % 7}")
                            store.commit(id, haapiEntry())
                            if (i % 2 == 0) store.close(id)
                        } catch (_: HaapiAccessorStore.StoreException) {
                            // refusals and commits lost to a clear() are expected here
                        }
                    }
                } finally {
                    latch.countDown()
                }
            }
        }
        val finished = latch.await(5, TimeUnit.SECONDS)
        executor.shutdownNow()
        assertTrue("every task finished: a deadlock fails the test instead of hanging it", finished)

        store.clear()
        assertTrue(store.clear().isEmpty())
        repeat(7) { n -> store.reserve("account-$n") }
    }

    // endregion
}

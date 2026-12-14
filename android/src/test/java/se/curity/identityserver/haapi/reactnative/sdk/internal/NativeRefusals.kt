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

import se.curity.identityserver.haapi.android.driver.DriverErrorCodes
import se.curity.identityserver.haapi.android.driver.HaapiRedirectRefusal
import se.curity.identityserver.haapi.android.driver.IdsvrHaapiException
import se.curity.identityserver.haapi.android.driver.UnrecoverableAction

/**
 * The exception the native SDK throws when a request is answered with an HTTP redirect it refuses to follow
 * (`RedirectRefusal.kt`), texts verbatim. The same exception reaches the bridge from a flow call and from a token
 * request.
 */
internal fun nativeRedirectRefusal(statusCode: Int): IdsvrHaapiException.Unrecoverable =
    IdsvrHaapiException.Unrecoverable(
        action = UnrecoverableAction.IntrospectCause,
        error = DriverErrorCodes.HAAPI_REDIRECT_REFUSED,
        errorDescription = "Refused to follow an HTTP redirect.",
        message =
            "The server answered with an HTTP redirect, which the SDK never follows. Check the identity " +
                "server or reverse-proxy configuration.",
        // The cause's constructor is internal to the native SDK, so it is reached reflectively.
        cause =
            HaapiRedirectRefusal::class.java
                .getDeclaredConstructor(Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .newInstance(statusCode),
    )

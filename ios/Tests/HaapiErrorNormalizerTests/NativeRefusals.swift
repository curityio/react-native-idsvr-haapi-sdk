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

/// The refusals the native SDK raises itself, as the bridge receives them: the `IdsvrError` fields of the
/// `HaapiError` (redirect, transport, configuration, App Attest limit) or internal `HaapiSdkError` (foreign
/// target, refused link) the native SDK returns, texts verbatim.
///
/// The native refusal causes have internal initializers, so a bridge test cannot build a `HaapiError` carrying
/// one; these values reach the normalizer through the same `IdsvrError` fields. One real refusal is produced
/// natively instead: `InsecureHttpEndpointsConversionTests` has `HaapiManager` refuse an http address, which pins
/// that the normalizer reads a refusal before the `HaapiError` case carrying it. The Android bridge tests build
/// the same refusals from the Android SDK (`NativeRefusals.kt`).
struct NativeRefusal: IdsvrError, Error {
    let error: String
    let errorDescription: String?
    let failureReason: String
    let recoverySuggestion: IdsvrErrorHandling
    let cause: Error?

    /// What `followLink` returns for a target that is not the configured identity server.
    static let refusedLink = NativeRefusal(
        error: "non_haapi_link",
        errorDescription: "Refusing to follow a link whose target is not the configured identity server.",
        failureReason: "The link target is not the configured identity server. "
            + "Check the identity server or reverse-proxy configuration.",
        recoverySuggestion: .unrecoverable(action: .introspectCause),
        cause: nil
    )

    /// What `submitForm` and a redirection step return for a target on neither configured host.
    static let foreignTarget = NativeRefusal(
        error: "foreign_haapi_target",
        errorDescription: "Refusing to send a HAAPI request to a target that is not the configured identity server.",
        failureReason: "The request target is not the configured identity server. "
            + "Check the identity server or reverse-proxy configuration.",
        recoverySuggestion: .unrecoverable(action: .introspectCause),
        cause: nil
    )

    /// A request answered with an HTTP redirect, which the SDK never follows. The cause names the status only.
    static func redirectRefused(statusCode: Int) -> NativeRefusal {
        NativeRefusal(
            error: "haapi_redirect_refused",
            errorDescription: "Refused to follow an HTTP redirect.",
            failureReason: "The server answered with an HTTP redirect, which the SDK never follows. "
                + "Check the identity server or reverse-proxy configuration.",
            recoverySuggestion: .unrecoverable(action: .introspectCause),
            cause: Cause("HTTP \(statusCode) redirect refused: the SDK does not follow redirects.")
        )
    }

    /// A request to a non-https URL while mutual TLS is configured. The cause names the scheme only.
    static let insecureTransport = NativeRefusal(
        error: "insecure_transport",
        errorDescription: "Refused to send a request to a non-https URL: mutual TLS requires https.",
        failureReason: "Mutual TLS is configured, so every endpoint must be https. Check the configured endpoint URLs.",
        recoverySuggestion: .unrecoverable(action: .introspectCause),
        cause: Cause("Refused a request over http: mutual TLS requires https.")
    )

    /// Creating a manager or an accessor with an http base URL while http is not permitted.
    static let insecureBaseUrl = NativeRefusal(
        error: "insecure_haapi_configuration",
        errorDescription: "The configured base URL does not use https. HAAPI traffic carries credentials and device "
            + "attestation, so it is refused. Set allowInsecureHttpEndpoints to true to permit an http address "
            + "deliberately.",
        failureReason: "HAAPI traffic carries credentials and device attestation, so the identity server must be "
            + "addressed over https.",
        recoverySuggestion: .unrecoverable(action: .modifyConfiguration(
            reason: "Configure the base URL with an https URL, or set allowInsecureHttpEndpoints to true to permit an "
                + "http address deliberately."
        )),
        cause: Cause("The configured base URL does not use https.")
    )

    /// A new App Attest key refused because the app-wide key limit is reached. `HaapiError.attestationFailure`
    /// appends its cause's `debugDescription` (`String(describing:)` + `localizedDescription`), so the cause's
    /// sentence appears twice in the description.
    static let attestationLimited: NativeRefusal = {
        let limit = "App Attest key generation is temporarily limited; the next attempt is allowed after "
            + "2026-11-27T13:00:00Z."
        return NativeRefusal(
            error: "attestation_limited",
            errorDescription: "The attestation procedure failed: \(limit) \(limit)",
            failureReason: "New App Attest keys were requested too often, so the SDK stopped generating them to keep "
                + "Apple from throttling the app. A new key is regained each hour.",
            recoverySuggestion: .retryable(condition: .whenAppInForeground),
            cause: Cause(limit)
        )
    }()

    /// A native refusal cause: the bridge reads only its `localizedDescription`.
    struct Cause: LocalizedError {
        let errorDescription: String?

        init(_ description: String) {
            errorDescription = description
        }
    }
}

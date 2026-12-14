internal import Expo
import React
import ReactAppDependencyProvider
// Explicit access level: this target already uses `internal import Expo`, and Swift 6
// rejects mixing implicit and explicit import access levels for the same module.
internal import IdsvrHaapiReactNativeSdk

// MARK: - Development-only TLS bypass
//
// A locally installed Identity Server is reached over HTTPS at the host machine's IP with a
// self-signed certificate, which URLSession rejects (NSURLErrorDomain -1202). The SDK resolves
// its URLSession through NativeRegistry, so the app injects one that accepts any server trust
// — the iOS counterpart of UnsafeHttpURLConnectionResolver on Android.
//
// Selected only when the configuration asks for URLSessionOption.custom; the SDK's own resolver
// returns nil for that key precisely so a host app can supply this. Example app only — never
// shipped in the SDK, and never appropriate for a production client.

private final class TrustAnyServerCertificateDelegate: NSObject, URLSessionDelegate, @unchecked Sendable {
  func urlSession(
    _ session: URLSession,
    didReceive challenge: URLAuthenticationChallenge,
    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
  ) {
    guard challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust,
          let serverTrust = challenge.protectionSpace.serverTrust
    else {
      // Anything that is not a server-trust challenge keeps standard handling.
      completionHandler(.performDefaultHandling, nil)
      return
    }
    completionHandler(.useCredential, URLCredential(trust: serverTrust))
  }
}

struct UnsafeURLSessionResolver: Resolver {
  typealias Item = URLSession

  // URLSessionOption is internal to the SDK, so the app matches its raw value.
  private static let customOptionKey = "custom"

  nonisolated(unsafe) private static let session = URLSession(
    configuration: .default,
    delegate: TrustAnyServerCertificateDelegate(),
    delegateQueue: nil
  )

  func resolve(for key: String) -> URLSession? {
    key == Self.customOptionKey ? Self.session : nil
  }
}

// The app target builds in Swift 6 language mode (plugins/withExampleIosBuildSettings.js), where
// the template's conformance must be isolated to the main actor; Expo's scene delegate reads it there.
@main
class AppDelegate: ExpoAppDelegate, @MainActor ExpoReactNativeFactoryProvider {
  var window: UIWindow?

  var reactNativeDelegate: ExpoReactNativeFactoryDelegate?
  var reactNativeFactory: RCTReactNativeFactory?

  public override func application(
    _ application: UIApplication,
    didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
  ) -> Bool {
    NativeRegistry.shared.addResolver(UnsafeURLSessionResolver())

    let delegate = ReactNativeDelegate()
    let factory = ExpoReactNativeFactory(delegate: delegate)
    delegate.dependencyProvider = RCTAppDependencyProvider()

    reactNativeDelegate = delegate
    reactNativeFactory = factory

    // The window is created and React Native is started by `SceneDelegate` under the
    // scene-based life cycle (required by the iOS 27 SDK).
    return super.application(application, didFinishLaunchingWithOptions: launchOptions)
  }
}

class ReactNativeDelegate: ExpoReactNativeFactoryDelegate {
  // Extension point for config-plugins

  override func sourceURL(for bridge: RCTBridge) -> URL? {
    // needed to return the correct URL for expo-dev-client.
    bridge.bundleURL ?? bundleURL()
  }

  override func bundleURL() -> URL? {
#if DEBUG
    return RCTBundleURLProvider.sharedSettings().jsBundleURL(forBundleRoot: ".expo/.virtual-metro-entry")
#else
    return Bundle.main.url(forResource: "main", withExtension: "jsbundle")
#endif
  }
}

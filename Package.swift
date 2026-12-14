// swift-tools-version: 6.0
//
// The Swift package manifest of the iOS bridge. Expo's Swift Package Manager mode
// (`expo.experiments.swiftPackageManager`) builds this module from it instead of from the podspec,
// so this is where the bridge declares the HAAPI iOS SDK to apps built that way. ExpoModulesCore
// and React Native come from Expo's tooling, as they do for Expo's own modules.
//
// The HAAPI SDK version is written by `scripts/sync-haapi-version.js` from `package.json`
// (`haapi.ios.version`); change it there. `src/__tests__/spm-manifest.test.ts` checks the rest.
import PackageDescription

let package = Package(
    name: "identityserver-haapi-react-native-sdk",
    platforms: [.iOS("16.4")],
    products: [
        .library(name: "IdsvrHaapiReactNativeSdk", targets: ["IdsvrHaapiReactNativeSdk"]),
    ],
    dependencies: [
        .package(url: "https://github.com/curityio/ios-idsvr-haapi-sdk-dist.git", exact: "5.8.0"),
    ],
    targets: [
        .target(
            name: "IdsvrHaapiReactNativeSdk",
            dependencies: [.product(name: "IdsvrHaapiSdk", package: "ios-idsvr-haapi-sdk-dist")],
            path: "ios",
            sources: [
                "Configurations", "Internal", "Logging", "Representations",
                "IdsvrHaapiReactNativeSdkModule.swift", "NativeRegistry.swift",
                "NativeRegistry+Shared.swift", "Resolver.swift",
            ],
            swiftSettings: [.swiftLanguageMode(.v6)]
        ),
    ]
)

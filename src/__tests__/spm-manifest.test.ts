/*
 * Copyright (C) 2026 Curity AB. All rights reserved.
 *
 * The contents of this file are the property of Curity AB.
 * You may not copy or use this file, in either source code
 * or executable form, except in compliance with terms
 * set by Curity AB.
 *
 * For further information, please contact Curity AB.
 */

// Guard for the package's Swift package manifest, `Package.swift` at the package root.
//
// Expo's Swift Package Manager mode (`experiments.swiftPackageManager`) builds this module from that
// manifest instead of the podspec, so the manifest is what declares the HAAPI iOS SDK to an app built
// that way. It follows the shape Expo uses for its own modules: no dependency on ExpoModulesCore or
// React (Expo's tooling supplies them), the podspec's iOS floor, the HAAPI SDK pinned exactly, the bridge sources listed
// explicitly under `ios/` (never the test tree), Swift 6 language mode and no resources. Xcode
// bundles some file types it finds anywhere under the target's folder (a privacy manifest, `.lproj`
// folders, asset catalogs, ...) even when the manifest declares no resources, so any such file in
// `ios/` must be excluded, and every excluded path must exist (SwiftPM warns about one that doesn't).
//
// The manifest is read with `swift package dump-package`, the same evaluation SwiftPM performs, so the
// checks see what Expo's tooling sees rather than the file's text. This suite therefore needs a Swift
// toolchain on PATH. Without one it fails and says what to install. It never skips, so a machine
// without Swift cannot pass it by leaving the checks out.
//
// Fix on failure: edit `Package.swift` so the named rule holds. The HAAPI pin is written by
// `npm run sync:haapi-version`; a new Swift file or folder under `ios/` goes into `sources`.

import { execFileSync } from "child_process";
import * as fs from "fs";
import * as os from "os";
import * as path from "path";

const ROOT = path.resolve(__dirname, "..", "..");
const IOS_DIR = path.join(ROOT, "ios");
const IOS_VERSION = JSON.parse(fs.readFileSync(path.join(ROOT, "package.json"), "utf8")).haapi.ios.version;
// The podspec's deployment floor: both build modes must ask apps for the same iOS version.
const IOS_FLOOR = fs
    .readFileSync(path.join(IOS_DIR, "IdsvrHaapiReactNativeSdk.podspec"), "utf8")
    .match(/:ios\s*=>\s*'([^']+)'/)[1];

const TARGET = "IdsvrHaapiReactNativeSdk";
const HAAPI_PACKAGE = "ios-idsvr-haapi-sdk-dist";
const HAAPI_PRODUCT = "IdsvrHaapiSdk";

// Directories that hold tests or build output, never bridge sources.
const NON_SOURCE_DIRS = new Set(["Tests", "Pods", "build", "node_modules"]);

// File types Xcode treats as resources of a Swift package target without being told to.
const AUTO_RESOURCE_EXTENSIONS = [
    ".xcprivacy", ".lproj", ".xcassets", ".xcstrings", ".strings", ".stringsdict", ".xib",
    ".storyboard", ".xcdatamodel", ".xcdatamodeld", ".xcmappingmodel", ".metal",
];

function isNonSourceDir(name) {
    return NON_SOURCE_DIRS.has(name) || name.startsWith(".") || name.endsWith(".xcodeproj") || name.endsWith(".xcworkspace");
}

/** Evaluates the manifest in `dir` the way SwiftPM does and returns its JSON description. */
function dumpPackage(dir, env = process.env) {
    const scratch = fs.mkdtempSync(path.join(os.tmpdir(), "spm-manifest-"));
    try {
        let json;
        try {
            json = execFileSync(
                "swift",
                ["package", "dump-package", "--package-path", dir, "--scratch-path", scratch],
                { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"], env }
            );
        } catch (error) {
            if (error.code === "ENOENT") {
                throw new Error(
                    "spm-manifest.test.ts needs a Swift toolchain on PATH to run `swift package dump-package`: " +
                        "Xcode on macOS (the CI agents have it), or a swift.org toolchain on Linux."
                );
            }
            throw error;
        }
        return JSON.parse(json);
    } finally {
        fs.rmSync(scratch, { recursive: true, force: true });
    }
}

/** Every bridge `.swift` file under `iosDir`, relative to it with `/` separators. */
function iosSwiftFiles(iosDir) {
    const found = [];
    const walk = (dir) =>
        fs.readdirSync(dir, { withFileTypes: true }).forEach((entry) => {
            const full = path.join(dir, entry.name);
            if (entry.isDirectory()) {
                if (!isNonSourceDir(entry.name)) {
                    walk(full);
                }
            } else if (entry.name.endsWith(".swift") && !(dir === iosDir && entry.name === "Package.swift")) {
                found.push(path.relative(iosDir, full).split(path.sep).join("/"));
            }
        });
    walk(iosDir);
    return found.sort();
}

/** Every file or folder under `iosDir` that Xcode would bundle as a resource, relative to it. */
function iosAutoResources(iosDir) {
    const found = [];
    const walk = (dir) =>
        fs.readdirSync(dir, { withFileTypes: true }).forEach((entry) => {
            const full = path.join(dir, entry.name);
            if (AUTO_RESOURCE_EXTENSIONS.some((extension) => entry.name.endsWith(extension))) {
                found.push(path.relative(iosDir, full).split(path.sep).join("/"));
            } else if (entry.isDirectory() && !isNonSourceDir(entry.name)) {
                walk(full);
            }
        });
    walk(iosDir);
    return found.sort();
}

/** Every file named `Package.swift` under `root`, outside the example app and build output. */
function packageManifests(root) {
    const found = [];
    const walk = (dir) =>
        fs.readdirSync(dir, { withFileTypes: true }).forEach((entry) => {
            const full = path.join(dir, entry.name);
            if (entry.isDirectory()) {
                if (!(dir === root && entry.name === "example") && !isNonSourceDir(entry.name)) {
                    walk(full);
                }
            } else if (entry.name === "Package.swift") {
                found.push(path.relative(root, full).split(path.sep).join("/"));
            }
        });
    walk(root);
    return found.sort();
}

function covers(entry, file) {
    return file === entry || file.startsWith(entry + "/");
}

/** The rules the manifest breaks, one readable line each; empty when it holds. */
function manifestViolations(dump, swiftFiles, iosDir, iosVersion, autoResources) {
    const violations = [];

    const dependencies = dump.dependencies.map((dependency) => (dependency.sourceControl || [{}])[0]);
    const identities = dependencies.map((dependency) => dependency.identity || JSON.stringify(dependency));
    if (identities.length !== 1 || identities[0] !== HAAPI_PACKAGE) {
        violations.push(`dependencies must be exactly [${HAAPI_PACKAGE}], found [${identities.join(", ")}]`);
    }
    const haapi = dependencies.find((dependency) => dependency.identity === HAAPI_PACKAGE);
    if (haapi) {
        const exact = haapi.requirement && haapi.requirement.exact;
        if (!exact || exact[0] !== iosVersion) {
            violations.push(
                `${HAAPI_PACKAGE} must be pinned exactly to haapi.ios.version ${iosVersion}, found ${JSON.stringify(haapi.requirement)}`
            );
        }
    }

    const platforms = dump.platforms.map((platform) => `${platform.platformName} ${platform.version}`);
    if (platforms.join(",") !== `ios ${IOS_FLOOR}`) {
        violations.push(`platforms must be exactly [ios ${IOS_FLOOR}] (the podspec's floor), found [${platforms.join(", ")}]`);
    }

    const products = dump.products.map((product) => product.name + " -> " + product.targets.join(","));
    if (
        dump.products.length !== 1 ||
        dump.products[0].name !== TARGET ||
        !dump.products[0].type.library ||
        dump.products[0].targets.join(",") !== TARGET
    ) {
        violations.push(`products must be one library ${TARGET} of target ${TARGET}, found [${products.join("; ")}]`);
    }

    const targetNames = dump.targets.map((target) => target.name);
    if (targetNames.length !== 1 || targetNames[0] !== TARGET) {
        violations.push(`targets must be exactly [${TARGET}], found [${targetNames.join(", ")}]`);
    }
    const target = dump.targets.find((candidate) => candidate.name === TARGET);
    if (!target) {
        return violations;
    }

    if (target.path !== "ios") {
        violations.push(`target path must be "ios", found ${JSON.stringify(target.path)}`);
    }

    const linksHaapi = target.dependencies.some(
        (dependency) => dependency.product && dependency.product[0] === HAAPI_PRODUCT && dependency.product[1] === HAAPI_PACKAGE
    );
    if (!linksHaapi) {
        violations.push(`target must depend on product ${HAAPI_PRODUCT} of ${HAAPI_PACKAGE}`);
    }

    if (!Array.isArray(target.sources)) {
        violations.push("target must list its sources explicitly");
    } else {
        target.sources.forEach((entry) => {
            if (!fs.existsSync(path.join(iosDir, entry))) {
                violations.push(`sources entry "${entry}" does not exist under ios/`);
            }
            if (covers("Tests", entry)) {
                violations.push(`sources entry "${entry}" is under ios/Tests/`);
            }
        });
        swiftFiles.forEach((file) => {
            if (!target.sources.some((entry) => covers(entry, file))) {
                violations.push(`ios/${file} is not covered by any sources entry`);
            }
        });
    }

    if (target.resources.length > 0) {
        violations.push(`resources must be empty, found ${JSON.stringify(target.resources)}`);
    }

    autoResources.forEach((file) => {
        if (!target.exclude.some((entry) => covers(entry, file))) {
            violations.push(`ios/${file} would be bundled into apps as a resource; add it to exclude`);
        }
    });
    target.exclude.forEach((entry) => {
        if (!fs.existsSync(path.join(iosDir, entry))) {
            violations.push(`exclude entry "${entry}" does not exist under ios/`);
        }
    });

    const swift6 = target.settings.some(
        (setting) =>
            setting.tool === "swift" &&
            setting.kind.swiftLanguageMode &&
            setting.kind.swiftLanguageMode._0 === "6" &&
            !setting.condition
    );
    if (!swift6) {
        violations.push("target must set Swift language mode 6");
    }

    return violations;
}

/** A deep copy of `dump` with `change` applied to it. */
function mutated(dump, change) {
    const copy = JSON.parse(JSON.stringify(dump));
    change(copy);
    return copy;
}

describe("Package.swift at the package root (read by Expo's Swift Package Manager mode)", () => {
    let dump;
    let swiftFiles;
    let autoResources;

    beforeAll(() => {
        dump = dumpPackage(ROOT);
        swiftFiles = iosSwiftFiles(IOS_DIR);
        autoResources = iosAutoResources(IOS_DIR);
    });

    const violationsOf = (candidate) => manifestViolations(candidate, swiftFiles, IOS_DIR, IOS_VERSION, autoResources);

    test("the manifest holds every rule", () => {
        expect(violationsOf(dump)).toEqual([]);
    });

    test("the bridge has Swift files for the manifest to cover", () => {
        expect(swiftFiles).toContain("IdsvrHaapiReactNativeSdkModule.swift");
        expect(swiftFiles.some((file) => file.startsWith("Tests/"))).toBe(false);
    });

    test("a dependency on ExpoModulesCore is refused", () => {
        const withExpo = mutated(dump, (copy) =>
            copy.dependencies.push({
                sourceControl: [{ identity: "expo-modules-core", requirement: { exact: ["58.1.0"] } }],
            })
        );
        expect(violationsOf(withExpo)).toEqual([
            `dependencies must be exactly [${HAAPI_PACKAGE}], found [${HAAPI_PACKAGE}, expo-modules-core]`,
        ]);
    });

    test("a HAAPI pin other than haapi.ios.version is refused", () => {
        const stale = mutated(dump, (copy) => {
            copy.dependencies[0].sourceControl[0].requirement = { exact: ["0.0.1"] };
        });
        expect(violationsOf(stale)).toEqual([
            `${HAAPI_PACKAGE} must be pinned exactly to haapi.ios.version ${IOS_VERSION}, found {"exact":["0.0.1"]}`,
        ]);
    });

    test("a HAAPI version range instead of an exact pin is refused", () => {
        const ranged = mutated(dump, (copy) => {
            copy.dependencies[0].sourceControl[0].requirement = { range: [{ lowerBound: IOS_VERSION, upperBound: "6.0.0" }] };
        });
        expect(violationsOf(ranged)).toEqual([expect.stringContaining(`must be pinned exactly to haapi.ios.version`)]);
    });

    test("a product with another name is refused", () => {
        const renamed = mutated(dump, (copy) => {
            copy.products[0].name = "RNIdsvrHaapiSdk";
        });
        expect(violationsOf(renamed)).toEqual([
            `products must be one library ${TARGET} of target ${TARGET}, found [RNIdsvrHaapiSdk -> ${TARGET}]`,
        ]);
    });

    test("a target with another name is refused", () => {
        const renamed = mutated(dump, (copy) => {
            copy.targets[0].name = "RNIdsvrHaapiSdk";
        });
        expect(violationsOf(renamed)).toEqual([
            `targets must be exactly [${TARGET}], found [RNIdsvrHaapiSdk]`,
        ]);
    });

    test("a target path other than ios is refused", () => {
        const moved = mutated(dump, (copy) => {
            copy.targets[0].path = ".";
        });
        expect(violationsOf(moved)).toEqual(['target path must be "ios", found "."']);
    });

    test("a target that does not depend on the HAAPI product is refused", () => {
        const unlinked = mutated(dump, (copy) => {
            copy.targets[0].dependencies = [];
        });
        expect(violationsOf(unlinked)).toEqual([`target must depend on product ${HAAPI_PRODUCT} of ${HAAPI_PACKAGE}`]);
    });

    test("a target without an explicit sources list is refused", () => {
        const implicit = mutated(dump, (copy) => {
            copy.targets[0].sources = null;
        });
        expect(violationsOf(implicit)).toEqual(["target must list its sources explicitly"]);
    });

    test("a sources entry that does not exist is refused and named", () => {
        const missing = mutated(dump, (copy) => {
            copy.targets[0].sources.push("Gone.swift");
        });
        expect(violationsOf(missing)).toEqual(['sources entry "Gone.swift" does not exist under ios/']);
    });

    test("a sources entry in the test tree is refused", () => {
        const tests = mutated(dump, (copy) => {
            copy.targets[0].sources.push("Tests");
        });
        expect(violationsOf(tests)).toEqual(['sources entry "Tests" is under ios/Tests/']);
    });

    test("a bridge Swift file no sources entry covers is refused and named", () => {
        const violations = manifestViolations(dump, swiftFiles.concat("Extensions/New.swift"), IOS_DIR, IOS_VERSION, autoResources);
        expect(violations).toEqual(["ios/Extensions/New.swift is not covered by any sources entry"]);
    });

    test("a declared resource is refused", () => {
        const withResource = mutated(dump, (copy) => {
            copy.targets[0].resources = [{ path: "PrivacyInfo.xcprivacy", rule: { process: {} } }];
        });
        expect(violationsOf(withResource)).toEqual([expect.stringContaining("resources must be empty")]);
    });

    test("a file Xcode would bundle that the manifest does not exclude is refused and named", () => {
        const violations = manifestViolations(dump, swiftFiles, IOS_DIR, IOS_VERSION, autoResources.concat("Strings/en.lproj"));
        expect(violations).toEqual(["ios/Strings/en.lproj would be bundled into apps as a resource; add it to exclude"]);
    });

    test("an exclude entry that does not exist is refused and named", () => {
        const stale = mutated(dump, (copy) => {
            copy.targets[0].exclude.push("Gone.xcprivacy");
        });
        expect(violationsOf(stale)).toEqual(['exclude entry "Gone.xcprivacy" does not exist under ios/']);
    });

    test("an iOS floor other than the podspec's is refused", () => {
        const lowered = mutated(dump, (copy) => {
            copy.platforms = [{ options: [], platformName: "ios", version: "15.1" }];
        });
        expect(violationsOf(lowered)).toEqual([
            `platforms must be exactly [ios ${IOS_FLOOR}] (the podspec's floor), found [ios 15.1]`,
        ]);
    });

    test("a manifest that declares no platform is refused", () => {
        // SwiftPM then falls back to its own oldest supported iOS, below the SDK's floor.
        const unset = mutated(dump, (copy) => {
            copy.platforms = [];
        });
        expect(violationsOf(unset)).toEqual([`platforms must be exactly [ios ${IOS_FLOOR}] (the podspec's floor), found []`]);
    });

    test("a Swift language mode other than 6 is refused", () => {
        const swift5 = mutated(dump, (copy) => {
            copy.targets[0].settings = [{ tool: "swift", kind: { swiftLanguageMode: { _0: "5" } } }];
        });
        expect(violationsOf(swift5)).toEqual(["target must set Swift language mode 6"]);
    });

    test("it is the package's only Package.swift outside the example app and build output", () => {
        expect(packageManifests(ROOT)).toEqual(["Package.swift"]);
    });
});

describe("the guard's helpers", () => {
    test("dumpPackage throws when the manifest does not evaluate", () => {
        const dir = fs.mkdtempSync(path.join(os.tmpdir(), "spm-manifest-broken-"));
        try {
            fs.writeFileSync(
                path.join(dir, "Package.swift"),
                '// swift-tools-version: 6.0\nimport PackageDescription\nlet package = Package(name: "broken", targets: [.target(name:)])\n'
            );
            expect(() => dumpPackage(dir)).toThrow(/Invalid manifest/);
        } finally {
            fs.rmSync(dir, { recursive: true, force: true });
        }
    });

    test("dumpPackage says what to install when swift is not on PATH", () => {
        const emptyBin = fs.mkdtempSync(path.join(os.tmpdir(), "spm-manifest-no-swift-"));
        try {
            expect(() => dumpPackage(ROOT, { ...process.env, PATH: emptyBin })).toThrow(
                "spm-manifest.test.ts needs a Swift toolchain on PATH to run `swift package dump-package`"
            );
        } finally {
            fs.rmSync(emptyBin, { recursive: true, force: true });
        }
    });

    test("iosAutoResources finds the files Xcode would bundle, outside tests and build output", () => {
        const ios = fs.mkdtempSync(path.join(os.tmpdir(), "spm-manifest-ios-"));
        try {
            ["PrivacyInfo.xcprivacy", "Module.swift", "Strings/en.lproj/Localizable.strings", "Tests/Fixture.xcprivacy", "Pods/x/y.xcassets/Contents.json", "build/z.xcprivacy"].forEach(
                (file) => {
                    fs.mkdirSync(path.dirname(path.join(ios, file)), { recursive: true });
                    fs.writeFileSync(path.join(ios, file), "x\n");
                }
            );
            expect(iosAutoResources(ios)).toEqual(["PrivacyInfo.xcprivacy", "Strings/en.lproj"]);
        } finally {
            fs.rmSync(ios, { recursive: true, force: true });
        }
    });

    test("packageManifests finds every Package.swift a tree holds, outside the example app and build output", () => {
        const root = fs.mkdtempSync(path.join(os.tmpdir(), "spm-manifest-tree-"));
        try {
            ["Package.swift", "ios/Package.swift", "example/ios/Package.swift", "ios/build/generated/Package.swift", "node_modules/x/Package.swift"].forEach(
                (file) => {
                    fs.mkdirSync(path.dirname(path.join(root, file)), { recursive: true });
                    fs.writeFileSync(path.join(root, file), "// manifest\n");
                }
            );
            expect(packageManifests(root)).toEqual(["Package.swift", "ios/Package.swift"]);
        } finally {
            fs.rmSync(root, { recursive: true, force: true });
        }
    });
});

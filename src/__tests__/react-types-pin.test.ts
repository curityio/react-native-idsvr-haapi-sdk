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

// CI guard for the React / @types/react version pins.
//
// The GitHub mirror smoke stage runs `npm install` against the public npm
// registry with no lockfile, so every range resolves fresh. A floating or
// bleeding-edge `@types/react` range — e.g. "~19.2.17", which means
// ">=19.2.17" and chases the newest patch — can demand a version the registry
// view does not have yet, so the smoke install dies with
// `ETARGET No matching version found for @types/react@...`.
//
// Rule: `react` and `@types/react` must both be EXACT pins (no ^ ~ * x range
// operators), `@types/react` must equal `react`, and `react` must equal the
// React that the installed Expo SDK bundles (`expo/bundledNativeModules.json`),
// so the SDK never asks a consumer's install for a second React. Enforced in
// BOTH the SDK package.json and example/package.json. The example is checked
// through the SDK's installed Expo: it must use the same Expo SDK line and the
// same React (CI runs these tests before example/node_modules is installed).
//
// Fix on failure: set `react` and `@types/react` to the React version the
// installed Expo bundles, in both package.json files, then refresh the
// lockfiles with `npm install --package-lock-only`.

import * as fs from "fs";
import * as path from "path";

const ROOT = path.resolve(__dirname, "..", "..");

function pkg(rel) {
    return JSON.parse(fs.readFileSync(path.join(ROOT, rel), "utf8"));
}

// Exact, range-free semver (rejects ^, ~, *, x, ranges, and pre-release tags).
const EXACT_SEMVER = /^\d+\.\d+\.\d+$/;

const MANIFESTS = [
    { label: "SDK package.json", rel: "package.json" },
    { label: "example/package.json", rel: "example/package.json" },
];

describe("React / @types/react pins are exact and aligned (mirror-smoke ETARGET guard)", () => {
    MANIFESTS.forEach(({ label, rel }) => {
        const manifest = pkg(rel);
        const deps = manifest.dependencies || {};
        const devDeps = manifest.devDependencies || {};
        const react = deps.react;
        const typesReact = devDeps["@types/react"] || deps["@types/react"];

        test(`${label}: react is an exact version pin`, () => {
            expect(react).toMatch(EXACT_SEMVER);
        });

        test(`${label}: @types/react is an exact version pin (no range — ranges chase the registry tip and break mirror-smoke)`, () => {
            expect(typesReact).toMatch(EXACT_SEMVER);
        });

        test(`${label}: @types/react equals react (types must not drift ahead of the pinned React)`, () => {
            expect(typesReact).toBe(react);
        });
    });

    test("react is pinned identically across the SDK and example manifests", () => {
        expect(pkg("example/package.json").dependencies.react).toBe(
            pkg("package.json").dependencies.react
        );
    });
});

describe("React is pinned to the React the installed Expo SDK bundles", () => {
    const installedExpo = pkg("node_modules/expo/package.json").version;
    const bundledReact = pkg("node_modules/expo/bundledNativeModules.json").react;
    const expoMajor = (spec) => String(spec).match(/\d+/)?.[0];

    test(`SDK package.json: react equals the react bundled by the installed expo ${installedExpo}`, () => {
        expect(pkg("package.json").dependencies.react).toBe(bundledReact);
    });

    test(`example/package.json: expo is on the same SDK line as the installed expo ${installedExpo}`, () => {
        expect(expoMajor(pkg("example/package.json").dependencies.expo)).toBe(expoMajor(installedExpo));
    });
});

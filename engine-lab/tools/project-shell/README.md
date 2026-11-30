# Project shell bundle

The Android app uses an offline bundle of the `just-bash` 3.6.1 browser distribution. It runs inside AndroidX JavaScriptEngine's isolated process. The wrapper starts each execution in `/workspace` with a fresh in-memory filesystem and a list of text-processing commands. It supplies no network, host filesystem, or tool callbacks. The Node zlib import in the upstream browser asset resolves to a disabled stub because the command allowlist excludes compression commands.

To regenerate the checked-in asset, run `npm ci --ignore-scripts` and `npm run build` from this directory with Node.js 22 or later. Regular Android builds use the checked-in asset without running npm. The package lock pins the tarball integrity, including the upstream `just-bash` SHA-512 `+osGKzPqnX4sdOBsaHFJvg1cr3izbkj3c3cyxnK6TLEHUOQrGdtylsrg8p5QjiWqBpyzylAyAY0CPd4KCQ9EUw==`.

- [just-bash 3.6.1 package](https://www.npmjs.com/package/just-bash/v/3.6.1)
- [Upstream source and license](https://github.com/vercel-labs/just-bash)

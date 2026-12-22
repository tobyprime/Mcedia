# Optional native runtime

The default `:mcedia-core-runtime:build` still includes all classifiers in
`supported_native_platforms`. To ship only Windows x64 natives, use
`-PruntimeNativePlatform=windows-x86_64`. To ship the same mod and Java APIs
without **any** native binaries:

```sh
./gradlew --configure-on-demand :mcedia-core-runtime:build -PruntimeNativePlatform=none
```

These are alternative builds of the same mod ID/version, not mods to install
side by side. Copy the desired jar from `mcedia-core-runtime/build/libs/`
before building another variant.

## Providing native archives

Build one archive per supported classifier, for example:

```sh
./gradlew --configure-on-demand :mcedia-core-runtime:nativeArchive -PruntimeNativePlatform=linux-x86_64
cd mcedia-core-runtime/build/native-archives
sha256sum mcedia-native-linux-x86_64-*.zip > SHA256SUMS-linux-x86_64
```

Serve `mcedia-native-<platform>-<runtime version>.zip` and `SHA256SUMS-<platform>`
from the same HTTPS directory on each mirror. Mirrors should serve identical
archives. If the launcher pins an archive SHA-256, the checksum file isn't
needed. A missing checksum or mismatched archive never authorizes installation.
Pinning a hash distributed separately from the mirrors is preferable.

## Opting in

Set `-Dmcedia.native.mirrors=<primary URL>,<fallback URL>` on the Fabric client
and optionally `-Dmcedia.native.sha256=<64 hex digits>` for the **current
platform's** archive. Only a missing native runtime starts a download. There
is no default download server; bundled natives do not require networking.
Installed natives are cached under `config/mcedia/native/<version>/<platform>`
in the game directory and reverified before loading. A pre-manifest cache
requires one verified download before reuse.

Integrations may instead call `NativeRuntime.configure(...)` themselves,
subscribe to `NativeRuntime.Status` via `addListener` / `removeListener`, and
call `downloadAsync()` on demand. Listeners run on the thread publishing the
status; dispatch UI updates to the client thread and do not wait for the
download from a listener. `isAvailable()` never downloads anything.

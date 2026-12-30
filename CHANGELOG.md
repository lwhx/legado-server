# Changelog

## [0.3.1](https://github.com/lwhx/legado-server/compare/v0.3.0...v0.3.1) (2026-12-30)


### Bug Fixes

* **local-library:** improve pagination navigation UX ([#6](https://github.com/lwhx/legado-server/issues/6)) ([09ba29d](https://github.com/lwhx/legado-server/commit/09ba29d3ad43e95acf7617af5b631e8b2778a90f))

## [0.3.0](https://github.com/lwhx/legado-server/compare/v0.2.1...v0.3.0) (2026-12-30)


### Features

* **local-library:** add in-book search, range filters, TOC regex preview, and anomaly cleanup ([4a2362a](https://github.com/lwhx/legado-server/commit/4a2362a5edd1c420da089a4a0bc0eab21e16e3c8))
* **local-library:** add page clamping, numeric page bar, jump-to-page, state persistence, and new-tab reading ([7fc6d37](https://github.com/lwhx/legado-server/commit/7fc6d37e22e2acdeb708d8f005045e65bec1ef79))
* **local-library:** add standalone local book library, read-only scanner, and byte-offset parser ([#2](https://github.com/lwhx/legado-server/issues/2)) ([c802d70](https://github.com/lwhx/legado-server/commit/c802d7092f8876adcf4dbc4cd5bf9de698cef5db))
* **release:** 用 release-please 版本化发版，产物与镜像带版本号 ([#110](https://github.com/lwhx/legado-server/issues/110)) ([77104a5](https://github.com/lwhx/legado-server/commit/77104a58253fe51ef3a749e0e2995e8ad864f86d))
* **video:** add stage 1 video classification, resolution API, and progress isolation ([1e36d3d](https://github.com/lwhx/legado-server/commit/1e36d3d0629748214f0ef06ad701b8c332f03c86))
* **video:** add stage 1 web video player, UI badges, progress resume, TOC refresh, and tests ([2a5aca9](https://github.com/lwhx/legado-server/commit/2a5aca96094fea8890106f655482df9b63921c06))
* **video:** add stage 2 controlled media proxy, expiry refresh, per-episode history, conflict resolution, and diagnostics ([0adc4a0](https://github.com/lwhx/legado-server/commit/0adc4a060e81b3940b434bd8fc13a13d358949b5))
* **video:** add stage 3 portrait swipe, long-press 2x, 3x speed, PiP auto-hide, controlled prefetch, and A11y ([1e052c8](https://github.com/lwhx/legado-server/commit/1e052c84c63f32e60ac60824475aac027f3f9f46))
* **video:** complete remaining spec polish items (androidCompat, mixed-content, isolated iframe, narrow channels & confirmations) ([cb2fc22](https://github.com/lwhx/legado-server/commit/cb2fc22db5ddaee4dd544feda33cc476dd908b6e))


### Bug Fixes

* **local-library:** move EPUB recovery parse outside cache lock ([7a03656](https://github.com/lwhx/legado-server/commit/7a036566ab67d5dc144f20e4a6ff8ebd2d1f8528))
* **local-library:** polish browsing states and mobile filters ([22281b2](https://github.com/lwhx/legado-server/commit/22281b24223b4c298adcff5857c24d4420e10490))
* **local-library:** preserve mount recovery and integrity states ([1ad3aaf](https://github.com/lwhx/legado-server/commit/1ad3aaf5ce9c50b6439cbacb994a84ae05231a73))
* **local-library:** resolve round-2 review P0/P1 issues across parser, storage, dedup, scheduler, and migration ([#4](https://github.com/lwhx/legado-server/issues/4)) ([b2f34f9](https://github.com/lwhx/legado-server/commit/b2f34f9add413ee74c0731670eb3ccaa0f5918e1))
* **local-library:** round-3 consistency, safety, stability, UX enhancements and 2GB+ stress benchmark ([#5](https://github.com/lwhx/legado-server/issues/5)) ([4e5bb86](https://github.com/lwhx/legado-server/commit/4e5bb86945da3d87bc55d1fa14203eca336b6265))
* **local-library:** round-4 data safety, reliability, caching, performance fixes and 120-file batch regression ([600fd55](https://github.com/lwhx/legado-server/commit/600fd559a3053392e46616b4aae20f0f19521650))
* **local-library:** round-5 consistency, performance, batch tracking, queue index tuning and 12GB benchmark ([465170b](https://github.com/lwhx/legado-server/commit/465170beb976eaddfbda9f518a2ac8ab537e3906))
* **reader:** 目录为空时不再整屏崩溃，改为提示空态 ([#112](https://github.com/lwhx/legado-server/issues/112)) ([b2aa1e6](https://github.com/lwhx/legado-server/commit/b2aa1e6edfa0608c877ddd54fa8151bbfa2752d4))
* **video,build:** fix schema contract test, background stop coroutine race, and V1-V6 video playback reliability ([f60670e](https://github.com/lwhx/legado-server/commit/f60670e2317e7e19a0a269be5bfeec6c0e4b7225))


### Performance Improvements

* **local-library:** refresh mount health only when needed ([8fc34f3](https://github.com/lwhx/legado-server/commit/8fc34f3c40a4185a97df48fe0a2a98aa9271c337))

## [0.2.1](https://github.com/lukelzlz/legado-server/compare/v0.2.0...v0.2.1) (2026-12-09)


### Bug Fixes

* **reader:** 目录为空时不再整屏崩溃，改为提示空态 ([#112](https://github.com/lukelzlz/legado-server/issues/112)) ([b2aa1e6](https://github.com/lukelzlz/legado-server/commit/b2aa1e6edfa0608c877ddd54fa8151bbfa2752d4))

## [0.2.0](https://github.com/lukelzlz/legado-server/compare/v0.1.0...v0.2.0) (2026-12-06)


### Features

* **release:** 用 release-please 版本化发版，产物与镜像带版本号 ([#110](https://github.com/lukelzlz/legado-server/issues/110)) ([77104a5](https://github.com/lukelzlz/legado-server/commit/77104a58253fe51ef3a749e0e2995e8ad864f86d))

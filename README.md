# hive-photocraft

<!-- hive-badges -->

[![Clojars Project](https://img.shields.io/clojars/v/io.github.hive-agi/hive-photocraft.svg)](https://clojars.org/io.github.hive-agi/hive-photocraft)
[![cljdoc](https://cljdoc.org/badge/io.github.hive-agi/hive-photocraft)](https://cljdoc.org/d/io.github.hive-agi/hive-photocraft/CURRENT)
[![release](https://github.com/hive-agi/hive-photocraft/actions/workflows/release.yml/badge.svg)](https://github.com/hive-agi/hive-photocraft/actions/workflows/release.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](https://opensource.org/licenses/MIT)

<!-- /hive-badges -->

An agent can edit a running PhotoCraft document through hive's authenticated `photocraft` control tool.

![Hive Geometry, the finished PhotoCraft artwork](docs/showcase/hive-geometry.png)

## What it looks like

The [full run](docs/showcase/README.md) built this image in stages. Each frame is a screenshot from the PhotoCraft control session.

| Stage | Control call and result |
|---|---|
| ![Stage 00: starting canvas](docs/showcase/stage-00.png) | `ui.screenshot`: the starting canvas before the composition. |
| ![Stage 01: atmosphere](docs/showcase/stage-01-atmosphere.png) | `engine.execute` with `gradient.fill.create`, then `ui.screenshot`: a radial background. |
| ![Stage 02: lattice](docs/showcase/stage-02-lattice.png) | `engine.execute` with `shape.create`, then `ui.screenshot`: a compound honeycomb path. |
| ![Stage 03: spiral](docs/showcase/stage-03-spiral.png) | Repeated `engine.execute` with `shape.create`, then `ui.screenshot`: golden-angle lights. |
| ![Stage 04: geometry](docs/showcase/stage-04-geometry.png) | `engine.execute` with `shape.create`, then `ui.screenshot`: hexagon frames, circles and sun. |
| ![Stage 05: final](docs/showcase/stage-05-final.png) | `engine.execute` with `type.create` and `shape.create`, then `ui.screenshot`: title and rules. |

## Try it

Make the addon available to hive (its manifest is `resources/META-INF/hive-addons/hive-photocraft.edn`). In hive's `config.edn`, configure the addon by its manifest id. Use your own private token path, not a token value:

```clojure
{:addons {"hive.photocraft" {:control-port 7878
                              :token-ref {:scheme :file
                                          :path "/private/path/photocraft-control.token"}}}}
```

Start the desktop app with the **same** port and token file (`photocraft --control 7878 --control-token-file /private/path/photocraft-control.token`). With the addon mounted, ask hive for the current document:

```json
{"command":"control","method":"document.inspect","id":"inspect-1","params":{}}
```

This is a `photocraft` tool call, not a shell command. `command=catalog` lists available methods; `command=doctor` diagnoses the transport. The socket adapter only connects to loopback and authenticates with the token before sending a request. An app and a configured control channel are required for live edits.

## Measured

The pictured PhotoCraft run used an authenticated control channel with a token file (`:token-ref`). The sample setup above uses port **7878**; the checked-in art script records the run's port separately. The six stage screenshots and the final export above are its artifacts. The [run script](dev/art/hive_geometry.clj) records calls and elapsed time in memory, but this showcase does not claim an aggregate count or timing. The existing source-extraction and portability measurements are preserved below under **Measured and not verified**.

## What is available

| Layer | JVM | cljw | cljrs | cljs/node |
|---|---|---|---|---|
| Catalog lookup, validation, auth/request/reply values | yes | yes | yes | yes |
| JSON-lines codec (`hive-photocraft.json`) | yes | yes | yes | yes |
| `photocraft` IAddon tool; catalog/doctor/call/control | yes | no | no | no |
| Injected `ControlTransport` port; test stub and recorder | yes | no | no | no |
| Headless `photocraft-cli mcp --headless` stdio transport / window socket TCP / Rust engine cdylib | stdio yes / TCP yes / cdylib separate | planned | planned | no |

`photocraft` takes `command`: `catalog`, `doctor`, `call`, or `control`. `control` takes a catalogued `method`, optional `id` and `params`. `call` takes `id` (integer or string), `engine_command` (catalog id), and `params` (object). Without any transport it returns `:photocraft/unavailable` with the fix. The JVM addon resolves, in order, an injected `:transport`; a loopback socket transport from `:control-port` and `:token-ref`; or the windowless headless transport driving `photocraft-cli mcp --headless` (MCP JSON-RPC 2.0 over the child's stdio; see below). The cljrs Rust cdylib is documented separately in [native C ABI](docs/native-cabi.md). Every socket connection must send `auth` before requests. The JVM boundary renders unknown tool commands with hive-help; portable code answers errors as values.

### The session without a window

- **Program**: `:cli`, else `PHOTOCRAFT_CLI`, else the first `photocraft-cli` on `PATH` that is 0.24.6 or newer. An older one on `PATH` is passed over (doctor names it); an older one that you configured is refused with its version.
- **Time limit**: `:timeout-ms` for one request (default 120000). A program that does not answer in time is ended, and the next call starts a new session. So does a program that crashed. Unsaved documents of the ended session are lost, and doctor says so; no command is sent a second time.
- **Files**: `:read-roots` and `:write-roots` (lists of folders) confine what it may read and write.
- **Control methods**: `engine.execute`, `engine.commands`, `ui.inspect`, `ui.screenshot`, `app.open`, `app.save`, `jobs.list` and `jobs.cancel` work. The other 24 act on the open window and are refused with `:photocraft/needs-window`.
- **Answers**: both transports answer `{:ok {"id" id "ok" true "result" result}}`. `ui.screenshot` with a `path` writes the file; the picture itself is not in the answer.

## Repository map

- `resources/hive_photocraft/catalog.edn`: generated source-visible commands and control methods at PhotoCraft v0.24.6 (1041 commands, 32 control methods, revision 3d66f4e, version 0.24.6).
- `dev/extract_catalog.clj`: reproducible extractor; run from the repo root: `bb -cp dev -e '(require (quote extract-catalog)) (extract-catalog/-main "/path/to/photocraft" "<sha>")'` (or in a REPL with `(load-file "dev/extract_catalog.clj")` then `(extract-catalog/-main root sha)`).
- `src/hive_photocraft/{core,json}.cljc`: pure portable value objects, validation, wire encoding.
- `src/hive_photocraft/{catalog,transport,addon}.clj`, `transport/{socket,headless}.clj`: JVM resource, effect port (+ `TransportInfo`/`TransportLifecycle`), window socket and headless stdio transports, IAddon boundary.
- `test/hive_photocraft/`: focused test fixtures with injected stub, recorder and fault adapter; no `with-redefs`.
- `dev/hive_photocraft/portability.cljc`: shared 96-check four-runtime contract.
- `dev/verify_portability.sh`: cljw/cljrs/cljs gate; JVM leg optional and normally run in the existing cider session.

## Verify

`clojure -J-Xmx2g -M:test` runs kaocha (cold JVM; do not run while the cider JVM is active). During development in `hive-photocraft-core`'s cider nREPL, run `(clojure.test/run-tests 'hive-photocraft.core-test 'hive-photocraft.addon-test)` and `(hive-photocraft.portability/run-checks)` after loading `dev/hive_photocraft/portability.cljc`. `bash dev/verify_portability.sh cljw cljrs cljs` compiles the node leg with hive-cljs/shadow-cljs tooling. All portable namespaces require only clojure.core, clojure.string and clojure.edn/cljs.reader, not JVM-only dependencies.

## Measured and not verified

At tag v0.24.6 (storytold/photocraft, commit 3d66f4e, 2026-12-11), `dev/extract_catalog.clj` finds 1041 distinct command IDs and 32 control methods; the running `photocraft-cli 0.24.6 commands --json` lists 1040 of them (test.panic is not exposed live) and `photocraft-cli --version` reports 0.24.6 (3d66f4ef4). At reference commit 01b7995 (2026-11-17) the previous catalogue had 389 commands and 30 methods (at 47f9306 it found 271 and 28). The upstream registry includes dynamic definitions that source extraction cannot certify as complete; the remaining entries without an extracted params doc retain `See upstream CommandSpec`. That source-extraction measurement did not test the desktop app or full registry. The later live art session shown above used the authenticated desktop control channel; the separate [native C ABI](docs/native-cabi.md) documents its own build and tests. See [reference surface](docs/reference-surface.md). The portable 96-check contract is run independently on each runtime; it does not claim live PhotoCraft parity.

MIT, 2026 hive-agi. PhotoCraft upstream is MIT OR Apache-2.0 (its own license remains its own).

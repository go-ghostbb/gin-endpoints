# Gin Endpoints

English | [繁體中文](README.zh-TW.md)

A [gin](https://github.com/gin-gonic/gin) route plugin for GoLand and IntelliJ IDEA Ultimate (with the Go plugin).
It lists every gin route in your project with the path it is actually served at, including all `Group()` prefixes.

## Why

The built-in Endpoints tool window only follows `Group()` through local variables **inside one function**,
so the prefix is lost in one of the most common layouts:

```go
// main.go
v1 := r.Group("/api/v1")
user.RegisterRoutes(v1.Group("/users"))

// user/routes.go: built-in Endpoints only sees "/:id"
func RegisterRoutes(g *gin.RouterGroup) {
    g.GET("/:id", h.Get)   // this plugin: GET /api/v1/users/:id
}
```

This plugin traces router groups across functions and packages: through parameters, return values,
struct fields, interface methods and closures.

## Features

- **Gin Routes tool window** (right side): method, path, handler and location.
  - Filter and sort the list.
  - Double-click a route to jump to its registration.
  - Right-click for *Go to Handler* and *Copy Path*.
  - The list updates automatically when the code changes.
- **Inline route hints**: shows `🍸 GET /api/v1/users/:id` in small text at the end of each registration line.
  - Hover to underline it, then click to open a menu: *Copy Path*, *Copy URL*, *Copy as cURL*, *Show in Gin Routes*, *Go to Handler*.
  - Set the base URL used by *Copy URL* / *Copy as cURL* in the same menu (default `http://localhost:8080`, saved per project).
  - Turn the hints on or off with the toggle button in the Gin Routes toolbar.
- **Search Everywhere**: a *Gin Routes* tab (press <kbd>Shift</kbd> twice).
  - Fuzzy-search by path or handler.
  - Add a method prefix such as `POST /users`.
  - Paste a real URL such as `http://localhost:8080/api/v1/users/42?x=1` to find the matching `/api/v1/users/:id`.
- **Built-in Endpoints integration**: adds a *Gin* framework to the Endpoints tool window.
  The plugin also resolves gin routes in the built-in URL search and in the HTTP Client.
  This requires the bundled Microservices plugin, which GoLand and IntelliJ IDEA Ultimate include.

## Installation

1. Download the plugin ZIP, or build it yourself (see [Development](#development)).
2. Go to *Settings → Plugins → ⚙ → Install Plugin from Disk...* and select the ZIP.

Requirements: GoLand 2025.3 or later, or IntelliJ IDEA Ultimate 2025.3 or later with the Go plugin.

## Supported patterns

| Pattern | Example |
|---|---|
| Local variables, nested groups, `{}` blocks | `v1 := r.Group("/v1"); v1.GET(...)` |
| Groups passed as parameters across files and packages | `user.Register(v1.Group("/users"))` |
| One function mounted under several groups (listed once per group) | `registerCommon(v1); registerCommon(v2)` |
| Functions returning a group | `func newOps(e *gin.Engine) *gin.RouterGroup { return e.Group("/ops") }` |
| Struct fields and constructors | `&AdminRouter{group: g}` → `a.group.GET(...)` |
| Calls through interface methods (matched by type) | `for _, c := range ctrls { c.Register(api) }` |
| Closures (called immediately or assigned to a variable) | `func(g *gin.RouterGroup){...}(r.Group("/x"))` |
| Chaining and `Use()` | `r.Group("/x").Use(mw).GET(...)` |
| Path expressions | constants, `+`, `fmt.Sprintf`, `path.Join` |
| Registration methods | `GET POST PUT PATCH DELETE HEAD OPTIONS Any Handle Match Static StaticFS StaticFile StaticFileFS` |

Parts that cannot be resolved statically (for example a prefix read from a config file) are shown as
`{cfg.Prefix}` or `{?}` with a wavy underline; the route is still listed.
`*gin.Engine` is always treated as the root `/`. `_test.go` files and `vendor/` are ignored.

## Performance

Results are cached until Go code changes. A full analysis runs in the background and never blocks the editor:
it takes about 2 seconds for a 100-package / 1,200-route project and about 5 seconds for 400 packages / 4,800 routes.
See [docs/PERFORMANCE.md](docs/PERFORMANCE.md) for the measurements, and for how to see the numbers for your own project.

## Development

Requirements: JDK 21+ (the JBR bundled with GoLand works).

```bash
# Build against a local GoLand installation (no download; can also go in ~/.gradle/gradle.properties)
./gradlew buildPlugin -PplatformLocalPath="$HOME/Applications/GoLand.app"

# Start a sandbox IDE; open samples/gin-demo to try it out
./gradlew runIde -PplatformLocalPath="$HOME/Applications/GoLand.app"
```

The plugin ZIP is written to `build/distributions/`.

After a code change, restart `runIde` to pick it up; dynamic plugin reload does not currently work for this plugin.
`./gradlew prepareSandbox_runIde` updates the sandbox without starting the IDE.

### Tests

```bash
./gradlew test -PplatformLocalPath="$HOME/Applications/GoLand.app"

# Also run the performance scaling series (25 to 400 packages)
./gradlew test --tests '*GinPerformanceTest*' -PginPerfScaling=true -PplatformLocalPath="$HOME/Applications/GoLand.app"
```

| Test | What it covers |
|---|---|
| `GinRouteCollectorTest` | Integration tests on a real Go project. `samples/gin-demo` is the test data: every expected path written in its comments is verified |
| `GinPerformanceTest` | Generates a synthetic N-package project, measures the analysis time and checks that every route resolves completely |
| `GinPathsTest`, `GinRouteMatcherTest` | Unit tests for path joining and search matching |

The integration tests resolve imports in GOPATH mode.
`src/test/testData/goroot` is a stub Go SDK containing only `fmt`, `net/http` and `path`.
`src/test/testData/gopath` is a stub gin package with type and method signatures only.
If the sample starts using a new gin API, add it to the stub.

### Architecture

The UI packages only read from `GinRouteService`. The `analysis` package has no UI code.

| File | Role |
|---|---|
| `analysis/GinResolver.kt` | Core: interprocedural data-flow tracing (parameter ↔ call-site binding, return values, variables, fields, interfaces) |
| `analysis/GinRouteCollector.kt` | Finds candidate files via the word index and collects routes, with timing stats |
| `analysis/GinRouteService.kt` | Project-level cache, invalidated only when Go code changes |
| `analysis/GinRoute.kt`, `GinPaths.kt`, `GinPsi.kt` | Route model and index, gin-compatible path joining, Go PSI helpers |
| `ui/GinRoutesPanel.kt`, `GinRoutesToolWindowFactory.kt` | Gin Routes tool window |
| `hints/GinRouteInlayManager.kt`, `GinRouteInlayRenderer.kt`, `GinRouteInlayPopup.kt` | Inline hints: custom-drawn inlay, mouse handling and click menu |
| `search/GinRouteSearchContributor.kt`, `GinRouteMatcher.kt` | Search Everywhere tab. It intentionally uses the legacy API; the reason is at the top of the file |
| `endpoints/` | Built-in Endpoints and URL resolver integration (optional dependency on `com.intellij.microservices.ui`) |
| `GinIcons.kt`, `ui/GinUi.kt`, `GinBundle.kt` | Icons, shared UI helpers, UI strings |

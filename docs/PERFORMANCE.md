# Performance

English | [繁體中文](PERFORMANCE.zh-TW.md)

> Measured on 2026-12-11 with the GoLand 2026.3.1 test framework, macOS, JBR 25.
> Absolute numbers depend on the machine; look at the trends and ratios.

## 1. Method

`GinPerformanceTest` generates a synthetic project with N packages and 12 routes per package.
It uses the most expensive patterns on purpose:

```go
// main.go: every package receives its group from main; controllers are registered through an interface
api := r.Group("/api")
m0.Register(api)            // group passed across packages → call sites must be found
...
for _, c := range []Controller{m0.Controller{}, ...} {
    c.Register(api.Group("/ctl"))   // call through an interface → implementations must be found
}

// modN/routes.go
func Register(g *gin.RouterGroup) {      // every package has a function with the same name
    grp := g.Group("/modN")
    grp.GET("/r0", h.List) ... grp.GET("/r9", h.List)
    registerSub(grp.Group("/sub"))       // passed further down as gin.IRouter
}
```

Three cases are measured at each size:

| Case | Meaning |
|---|---|
| Cold | Code just changed; the whole project is analysed again |
| Cached | Code unchanged; the cached result is returned |
| After edit | One file edited (like pausing after typing); the whole project is analysed again |

To reproduce: `./gradlew test --tests '*GinPerformanceTest*' -PginPerfScaling=true`

## 2. Results

### 2.1 Before and after optimization

| Packages | Routes | Cold (before) | Cold (after) | After edit (before) | After edit (after) |
|---:|---:|---:|---:|---:|---:|
| 25 | 300 | 1.2 s | 0.76 s | 0.65 s | 0.50 s |
| 50 | 600 | 2.5 s | 1.3 s | 1.7 s | 0.84 s |
| 100 | 1,200 | 3.6 s | 1.9 s | 3.5 s | 1.4 s |
| 200 | 2,400 | 10.4 s | 3.0 s | 7.2 s | 2.2 s |
| 400 | 4,800 | **20.3 s** | **4.7 s** | **21.7 s** | **3.4 s** |

A cache hit takes **0.01–0.08 ms** at every size, because it only reads the result from memory.

Before the optimization, doubling the project size made analysis 2–3× slower, close to N².
After it, doubling the size makes analysis about 1.5× slower, close to linear.

### 2.2 Where the time went before (N = 400, cold, 18.7 s)

The original version had no per-item statistics.
These numbers were measured after adding them and applying the second, minor optimization from section 3, which is within about 8% of the original.

| Item | Count | Time | Share |
|---|---:|---:|---:|
| Find Usages: methods (`Controller.Register`) | 400 | 8.4 s | 45% |
| Find Usages: functions (`Register`, `registerSub`) | 800 | 6.2 s | 33% |
| Implementation search | 400 | 0.65 s | 3% |
| Find Usages: local variables | 401 | 0.28 s | 1% |
| Scanning candidate files and checking gin calls | | 1.5 s | 8% |
| Other (type inference, string evaluation) | | 1.7 s | 9% |

**Root cause:** Find Usages looks for one declaration at a time, and every search scans every file containing that name.
Names such as `Register`, `RegisterRoutes` or `Setup` are very common in large projects.
400 declarations with the same name × 400 files containing that word = 160,000 file scans.

### 2.3 Where the time goes now (N = 400, cold, 4.7 s)

| Item | Count | Time | Share |
|---|---:|---:|---:|
| Scanning candidate files and checking gin calls | | 1.5 s | 32% |
| Implementation search | 400 | 0.65 s | 14% |
| Find Usages: local variables | 401 | 0.32 s | 7% |
| Call-site scan by name (replaces 1,200 Find Usages calls) | **2** | 0.27 s | 6% |
| Other (type inference, string evaluation; 17,185 steps) | | 1.9 s | 41% |

## 3. Optimizations

| Optimization | Effect |
|---|---|
| **Scan each name once** (`GinResolver.callsNamed`): find every call to `Register(...)`, resolve each one once and cache it, then give each declaration only the calls that resolve to it | 1,200 Find Usages calls become 2 name scans; N² becomes linear. This is the main improvement |
| Cache Find Usages results and limit each search to the declaration's use scope | Small gain (variables, fields) |
| Invalidate the cache only when Go code changes (editing YAML or Markdown does not trigger analysis) | Avoids pointless re-analysis |
| Match interface calls by type (`GoSuperMethodSearch`) | Mainly a correctness fix; costs 0.65 s for 400 implementations, which is acceptable |

## 4. Impact in practice

**When analysis runs:** after Go code changes, the whole project is analysed again as soon as one of these needs the data:

- Inline hints: 0.6 s after you stop typing, for the open editors
- Gin Routes tool window: 1.5 s after you stop typing, when the window is visible
- Search Everywhere and the Endpoints tool window: when opened

Analysis runs on a background thread with write-action priority.
As soon as you type, a running analysis is cancelled and rescheduled, so **it never blocks the editor**.
The costs are background CPU use and a delay before the hints update.

**Estimate:** in a very large project (400 packages, 4,800 routes), hints update about 3–5 seconds after each pause in typing.
Typical projects (under 100 packages) take less than 2 seconds.

## 5. Possible further optimizations (not implemented)

| Idea | Expected effect | Cost / risk |
|---|---|---|
| **Incremental analysis**: re-analyse only the affected files | After an edit, analyse a few files instead of the whole project; the biggest win for large projects | High. Prefixes flow across files, so dependencies must be tracked, and mistakes produce wrong routes |
| Skip files syntactically during the scan (for example, files that neither import gin nor call functions with router parameters) | Could halve the scan phase (32%) | Medium. Routers can also come from type inference without importing gin |
| Cache `receiverKind` type-inference results | Part of "Other" (41%) | Low |
| Skip re-analysis when the edited file is unrelated to routing | Most edits would not trigger analysis | Medium. "Unrelated" is hard to decide; editing a constant can change a path |

These numbers are good enough for typical projects. Consider incremental analysis only if a large project actually becomes slow.

## 6. Numbers for your own project

After every analysis, the plugin writes one line to idea.log (*Help → Show Log in Finder/Explorer*):

```
Gin routes analysed: 22 routes from 18 registrations in 1189ms (scan 601ms: 3 files, 49 calls;
resolve: 94 steps, 16 searches 393ms {...}, 73 memo entries)
```

The same text appears as a tooltip when you hover over "N routes" in the top-right corner of the Gin Routes tool window.
